//! SQLite's own hooks: it times its statements, and says in its log which one failed of what.

use std::{
    borrow::Cow,
    cell::{Cell, RefCell},
    sync::Once,
};

use rusqlite::{
    Connection,
    ffi::SQLITE_SCHEMA,
    trace::{TraceEvent, TraceEventCodes, config_log},
};

use super::{Database, Statement, begin, end_transaction, record};
use crate::monitoring::{enabled, now, span::current};

static MAIN: Database = Database {
    system: "sqlite",
    name: Cow::Borrowed("main"),
};
static TELEMETRY: Database = Database {
    system: "sqlite",
    name: Cow::Borrowed("telemetry"),
};

thread_local! {
    /// The statement that failed last, and why.
    static FAILED: RefCell<Option<(String, String)>> = const { RefCell::new(None) };
    static LOCKED: Cell<&'static Database> = const { Cell::new(&MAIN) };
}

/// Notes which database this thread locked last: the log does not say where a statement was refused.
pub fn namespace(name: &'static str) {
    LOCKED.set(if name == TELEMETRY.name {
        &TELEMETRY
    } else {
        &MAIN
    });
}

/// Takes SQLite's log, which it only gives away before the first connection opens.
#[expect(unsafe_code)]
pub fn before_open() {
    static LOG: Once = Once::new();
    if enabled() {
        LOG.call_once(|| {
            // SAFETY: no connection exists yet, and the callback does not call SQLite.
            let _ = unsafe { config_log(Some(on_log)) };
        });
    }
}

/// Reports the statements of a connection.
pub fn hook(db: &Connection, telemetry: bool) {
    if enabled() {
        let report: fn(TraceEvent<'_>) = if telemetry {
            |event| on_trace(&TELEMETRY, event)
        } else {
            |event| on_trace(&MAIN, event)
        };
        db.trace_v2(TraceEventCodes::SQLITE_TRACE_PROFILE, Some(report));
    }
}

fn without_separator(sql: &str) -> &str {
    sql.trim().trim_end_matches(';').trim_end()
}

fn on_log(code: i32, line: &str) {
    // SQLite prepares a statement again by itself when the schema has changed.
    if code & 0xff == SQLITE_SCHEMA || current().is_none() {
        return;
    }
    // A statement that ran is about to be traced; one that was refused never is.
    if let Some((message, sql)) = aborted(line) {
        FAILED.replace(Some((sql.into(), message.into())));
    } else if let Some((message, sql)) = refused(line) {
        let at = now();
        record(
            LOCKED.get(),
            Statement {
                sql,
                start: at,
                end: at,
                rows: 0,
                error: Some(message.into()),
            },
        );
    }
}

/// `statement aborts at 12: UNIQUE constraint failed: users.email; [INSERT ...]`.
fn aborted(line: &str) -> Option<(&str, &str)> {
    let (_, failure) = line
        .strip_prefix("statement aborts at ")?
        .split_once(": ")?;
    let (message, sql) = failure.rsplit_once("; [")?;
    Some((
        message,
        without_separator(sql.strip_suffix(']').unwrap_or(sql)),
    ))
}

/// `no such table: x in "SELECT ..."`.
fn refused(line: &str) -> Option<(&str, &str)> {
    let (message, sql) = line.split_once(" in \"")?;
    Some((
        message,
        without_separator(sql.strip_suffix('"').unwrap_or(sql)),
    ))
}

fn on_trace(database: &Database, event: TraceEvent<'_>) {
    let TraceEvent::Profile(statement, elapsed) = event else {
        return;
    };
    let failed = FAILED.take();
    if current().is_none() {
        return;
    }
    let text = statement.sql();
    let sql = without_separator(&text);
    // What `PRAGMA optimize` runs by itself.
    if sql.contains("'main'.sqlite_stat") || sql.starts_with("ANALYZE \"main\".") {
        return;
    }
    let keyword = sql
        .split(|c: char| !c.is_ascii_alphabetic())
        .next()
        .unwrap_or_default();
    match keyword.to_ascii_uppercase().as_str() {
        "BEGIN" => begin(database),
        "COMMIT" | "END" | "ROLLBACK" => end_transaction(database),
        "SAVEPOINT" | "RELEASE" => {}
        _ => {
            let end = now();
            record(
                database,
                Statement {
                    sql,
                    start: end.saturating_sub(elapsed.as_nanos() as u64),
                    end,
                    rows: 0,
                    error: failed
                        .filter(|(statement, _)| statement == sql)
                        .map(|(_, message)| message),
                },
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failures_are_read_from_the_log() {
        assert_eq!(
            aborted(
                "statement aborts at 9: UNIQUE constraint failed: t.a; [INSERT INTO t VALUES (?);]"
            ),
            Some(("UNIQUE constraint failed: t.a", "INSERT INTO t VALUES (?)"))
        );
        assert_eq!(
            refused("no such table: x in \"SELECT * FROM x\""),
            Some(("no such table: x", "SELECT * FROM x"))
        );
        assert_eq!(aborted("recovered 3 frames from WAL file"), None);
    }
}
