//! The server's log: lines on stderr, which are exported too and linked to the span they were written in.

use opentelemetry_proto::tonic::{
    common::v1::any_value::Value,
    logs::v1::{LogRecord, SeverityNumber},
};

use super::{
    export::{Event, deliver, enabled},
    span::current,
    wire::{now, string, value},
};

pub fn log(message: &str) {
    log_fields(message, &[]);
}

/// The fields become attributes of the exported record.
pub fn log_fields(message: &str, fields: &[(&str, &str)]) {
    log_local(message);
    emit(severity(message), message, fields);
}

/// A line that is never exported, because it holds a secret.
pub fn log_local(message: &str) {
    let time = chrono::Local::now().format("%Y/%m/%d %H:%M:%S");
    eprintln!("{time} [tracewaybackend] {message}");
}

/// Exports why the server gives up; whoever calls this prints it.
pub fn fatal(message: &str) {
    emit((SeverityNumber::Fatal, "FATAL"), message, &[]);
}

fn severity(message: &str) -> (SeverityNumber, &'static str) {
    let word = message.split([':', ' ']).next().unwrap_or_default();
    match word.to_ascii_uppercase().as_str() {
        "ERROR" | "FATAL" | "FAILED" => (SeverityNumber::Error, "ERROR"),
        "WARN" | "WARNING" => (SeverityNumber::Warn, "WARN"),
        _ => (SeverityNumber::Info, "INFO"),
    }
}

fn emit((number, text): (SeverityNumber, &str), message: &str, fields: &[(&str, &str)]) {
    if !enabled() {
        return;
    }
    let ids = current().map(|ctx| ctx.ids());
    let at = now();
    deliver(Event::Log(LogRecord {
        time_unix_nano: at,
        observed_time_unix_nano: at,
        severity_number: number.into(),
        severity_text: text.into(),
        body: value(Value::StringValue(message.into())),
        attributes: fields
            .iter()
            .map(|(key, value)| string(key, *value))
            .collect(),
        trace_id: ids.map(|(trace, _)| trace.into()).unwrap_or_default(),
        span_id: ids.map(|(_, span)| span.into()).unwrap_or_default(),
        flags: ids.is_some().into(),
        ..Default::default()
    }));
}
