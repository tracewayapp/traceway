//! Errors and panics, with the frames of this crate's code that led to them.

use std::{
    backtrace::Backtrace,
    cell::RefCell,
    env,
    fmt::Display,
    panic,
    path::{Path, PathBuf},
};

use opentelemetry_proto::tonic::common::v1::KeyValue;

use crate::error::Error;

use super::{
    export::enabled,
    log::{log, log_local},
    span::{current, standalone},
    wire::string,
};

const ERROR: &str = "Error";
const PANIC: &str = "panic";

/// Something that went wrong, and where.
#[derive(Debug, Clone)]
pub struct Exception {
    kind: String,
    pub message: String,
    frames: String,
}

impl Exception {
    pub fn without_frames(kind: &str, message: &str) -> Self {
        Self {
            kind: kind.into(),
            message: message.into(),
            frames: String::new(),
        }
    }

    /// An error with the frames that called this.
    pub fn here(message: &str) -> Self {
        let step = CONTEXTS.with(|contexts| contexts.borrow().last().copied());
        let mut exception = Self::without_frames(ERROR, message);
        if let Some(step) = step {
            exception.context(step);
        }
        if enabled() {
            exception.frames = frames(&Backtrace::force_capture());
        }
        exception
    }

    pub fn context(&mut self, step: &str) {
        self.message = format!("{step}: {}", self.message);
    }

    pub fn attributes(&self) -> Vec<KeyValue> {
        let mut attributes = vec![
            string("exception.type", self.kind.as_str()),
            string("exception.message", self.message.as_str()),
        ];
        if !self.frames.is_empty() {
            attributes.push(string("exception.stacktrace", self.frames.as_str()));
        }
        attributes
    }

    /// Puts it on the current span, else in a trace of its own.
    fn report(&self) {
        if !enabled() {
            return log_local(&format!("ERROR: {}", self.message));
        }
        match current() {
            Some(ctx) => ctx.fail(self),
            None => standalone(self),
        }
    }
}

impl From<&str> for Exception {
    fn from(message: &str) -> Self {
        Self::here(message)
    }
}

impl From<&String> for Exception {
    fn from(message: &String) -> Self {
        Self::here(message)
    }
}

impl From<String> for Exception {
    fn from(message: String) -> Self {
        Self::here(&message)
    }
}

impl From<&anyhow::Error> for Exception {
    fn from(error: &anyhow::Error) -> Self {
        Self::here(&format!("{error:#}"))
    }
}

/// Its cause, with the frames of where that happened.
impl From<&Error> for Exception {
    fn from(error: &Error) -> Self {
        match error.cause() {
            Some(cause) => Self::clone(cause),
            None => Self::here(&error.to_string()),
        }
    }
}

impl From<Error> for Exception {
    fn from(error: Error) -> Self {
        Self::from(&error)
    }
}

thread_local! {
    static CONTEXTS: RefCell<Vec<&'static str>> = const { RefCell::new(Vec::new()) };
}

/// Names the step that internal errors are made in while it lives: they read `<step>: <cause>`.
pub struct ErrorContext(());

pub fn error_context(step: &'static str) -> ErrorContext {
    CONTEXTS.with(|contexts| contexts.borrow_mut().push(step));
    ErrorContext(())
}

impl Drop for ErrorContext {
    fn drop(&mut self) {
        CONTEXTS.with(|contexts| contexts.borrow_mut().pop());
    }
}

/// Reports an error that ends nothing.
pub fn capture(error: impl Display) {
    Exception::here(&error.to_string()).report();
}

/// Reports a failed call as `<context>: <cause>`.
pub fn capture_error(context: &str, cause: impl Into<Exception>) {
    let mut exception = cause.into();
    exception.context(context);
    exception.report();
}

/// Reports every panic, on the current span when there is one, and still has it printed.
pub fn install_panic_hook() {
    let previous = panic::take_hook();
    panic::set_hook(Box::new(move |info| {
        previous(info);
        if !enabled() {
            return;
        }
        let message = info.payload_as_str().unwrap_or("Box<dyn Any>");
        let exception = Exception {
            kind: PANIC.into(),
            ..Exception::here(message)
        };
        let Some(ctx) = current() else {
            return standalone(&exception);
        };
        if ctx.panicked(&exception) {
            log(&format!("ERROR: panic: {message}\n{}", exception.frames));
        }
    }));
}

/// The frames of this crate's own code, without what every error passes through: issues are grouped by
/// them, and an update of a library or of this module must not regroup them.
fn frames(backtrace: &Backtrace) -> String {
    const FILES: [&str; 4] = ["exception.rs", "span.rs", "sql.rs", "task.rs"];
    const FUNCTIONS: [&str; 3] = ["internal", "storage", "from"];
    let source = Path::new(env!("CARGO_MANIFEST_DIR")).join("src");
    let monitoring = source.join("monitoring");
    let text = backtrace.to_string();
    let mut lines = text.lines().map(str::trim_start).peekable();
    let mut out = String::new();
    while let Some(line) = lines.next() {
        // `12: path::of::function`, then `at file:line:column` where it is known.
        let Some((_, name)) = line
            .split_once(": ")
            .filter(|(n, _)| n.parse::<usize>().is_ok())
        else {
            continue;
        };
        let Some(location) = lines.next_if(|line| line.starts_with("at ")) else {
            continue;
        };
        let mut parts = location["at ".len()..].rsplitn(3, ':');
        let (Some(_), Some(line), Some(file)) = (parts.next(), parts.next(), parts.next()) else {
            continue;
        };
        let file = absolute(file);
        let function = without_generics(name);
        let mut path = function.rsplit("::").filter(|part| !part.is_empty());
        let function = path.next().unwrap_or(&function);
        if file.starts_with(&source)
            && !FUNCTIONS.contains(&function)
            && !FILES.iter().any(|name| file == monitoring.join(name))
        {
            out += &format!("{function}()\n    {}:{line}\n", file.display());
        }
    }
    out
}

/// std prints a path under the working directory relative to it.
fn absolute(file: &str) -> PathBuf {
    match file.strip_prefix("./") {
        Some(relative) => env::current_dir().unwrap_or_default().join(relative),
        None => file.into(),
    }
}

/// Type arguments and the numbers of closures change with unrelated edits.
fn without_generics(name: &str) -> String {
    let mut out = String::new();
    let mut depth = 0;
    let mut chars = name.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '<' => depth += 1,
            '>' => depth -= 1,
            '#' if depth == 0 && out.ends_with("{closure") => {
                while chars.next_if(char::is_ascii_digit).is_some() {}
            }
            _ if depth == 0 => out.push(c),
            _ => {}
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_lose_their_type_arguments() {
        for (name, want) in [
            ("traceway_rust::spans::store", "traceway_rust::spans::store"),
            (
                "core::ops::FnOnce<(A, B<C>)>::call",
                "core::ops::FnOnce::call",
            ),
            ("a::run::{closure#12}", "a::run::{closure}"),
        ] {
            assert_eq!(without_generics(name), want);
        }
    }
}
