//! What a command prints: its answer on stdout, or why there is none on stderr.
use crate::{
    answers::select,
    commands::{Context, logs},
    error::{Failure, Hint, Kind, Report},
    tables,
};
use clap::ValueEnum;
use serde_json::Value;
use std::io::{self, IsTerminal};

#[derive(Clone, Copy, PartialEq, ValueEnum)]
pub enum Mode {
    Json,
    Yaml,
    Table,
}

impl Mode {
    /// Tables are for people, so they are what a terminal gets unless told otherwise.
    pub fn or_default(asked: Option<Self>) -> Self {
        asked.unwrap_or_else(|| match io::stdout().is_terminal() {
            true => Self::Table,
            false => Self::Json,
        })
    }
}

/// Prints an answer. One that is text is a message, and printed as it is in every mode.
pub fn print(context: &Context, mut answer: Value) {
    if let Some(message) = answer.as_str() {
        return println!("{message}");
    }
    let args = context.args;
    let mode = Mode::or_default(args.output);
    if mode != Mode::Table {
        keep_fields(&mut answer, &args.fields);
    }
    match mode {
        Mode::Json => println!("{answer}"),
        // This crate quotes what only YAML 1.1 reads as something else than text: on, no, a time.
        Mode::Yaml => match serde_saphyr::to_string(&answer) {
            Ok(yaml) => print!("{yaml}"),
            Err(e) => eprintln!("the answer cannot be written as YAML: {e}"),
        },
        Mode::Table if logs::is_loki(&answer) => tables::log_lines(&args.command, &answer),
        Mode::Table => tables::print(context, &answer),
    }
}

/// Applies `--fields`, to every row of an answer that has rows.
fn keep_fields(answer: &mut Value, fields: &str) {
    let fields: Vec<_> = fields
        .split(',')
        .map(str::trim)
        .filter(|field| !field.is_empty())
        .collect();
    if fields.is_empty() {
        return;
    }
    let rows = match answer["data"].is_array() {
        true => &mut answer["data"],
        false => answer,
    };
    match rows {
        Value::Array(rows) => rows.iter_mut().for_each(|row| select(row, &fields)),
        answer => select(answer, &fields),
    }
}

pub fn debugging() -> bool {
    std::env::var("TRACEWAY_DEBUG").is_ok_and(|value| value == "1")
}

pub fn fail(failure: &Failure, mode: Option<Mode>) {
    let hint = match &failure.hint {
        Hint::Say(hint) => Some(hint.as_str()),
        _ => None,
    };
    if let Kind::Silent(_) = failure.kind {
        if debugging() {
            eprintln!("debug: {}", failure.message);
        }
        return;
    }
    if Mode::or_default(mode) == Mode::Table {
        eprintln!("Error: {}", failure.message);
        if let Some(hint) = hint {
            eprintln!("  Hint: {hint}");
        }
        return;
    }
    let report = Report {
        error: failure.kind.to_string(),
        message: &failure.message,
        hint,
        exit_code: failure.kind.exit_code(),
    };
    match serde_json::to_string(&report) {
        Ok(report) => eprintln!("{report}"),
        Err(e) => eprintln!("{e}"),
    }
}
