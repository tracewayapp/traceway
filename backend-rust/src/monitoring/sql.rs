//! Statement spans, named and folded as Go's db/dbtrace names and folds them.
use super::otel::{CLIENT, Ctx, current, finished, int, now, string};
use std::cell::RefCell;

const MAX_QUERY_TEXT: usize = 2048;

struct Token<'a> {
    text: &'a str,
    depth: usize,
}
fn word_byte(c: u8) -> bool {
    c == b'_' || c == b'.' || c >= 0x80 || c.is_ascii_alphanumeric()
}
fn skip_quoted(q: &[u8], start: usize, quote: u8) -> usize {
    let mut i = start + 1;
    while i < q.len() {
        if q[i] == quote {
            if q.get(i + 1) == Some(&quote) {
                i += 2;
                continue;
            }
            return i + 1;
        }
        i += 1;
    }
    q.len()
}
fn tokens(query: &str) -> Vec<Token<'_>> {
    let q = query.as_bytes();
    let (mut out, mut depth, mut i) = (Vec::new(), 0usize, 0);
    while i < q.len() {
        let c = q[i];
        if c == b'\'' {
            i = skip_quoted(q, i, b'\'');
        } else if c == b'-' && q.get(i + 1) == Some(&b'-') {
            while i < q.len() && q[i] != b'\n' {
                i += 1;
            }
        } else if c == b'/' && q.get(i + 1) == Some(&b'*') {
            match query[i + 2..].find("*/") {
                Some(end) => i += end + 4,
                None => return out,
            }
        } else if c == b'(' {
            out.push(Token { text: "(", depth });
            depth += 1;
            i += 1;
        } else if c == b')' {
            depth = depth.saturating_sub(1);
            i += 1;
        } else if c == b'"' || c == b'`' {
            let end = skip_quoted(q, i, c);
            out.push(Token {
                text: &query[i..end],
                depth,
            });
            i = end;
        } else if word_byte(c) {
            let start = i;
            while i < q.len() && word_byte(q[i]) {
                i += 1;
            }
            out.push(Token {
                text: &query[start..i],
                depth,
            });
        } else {
            i += 1;
        }
    }
    out
}
fn table(t: &Token) -> String {
    if t.text == "(" {
        return String::new();
    }
    t.text.trim_matches(['"', '`', '[', ']']).to_owned()
}
fn table_after(tokens: &[Token], keyword: &str) -> String {
    let (mut keyword, mut depth, mut i) = (keyword, 0, 0);
    while i < tokens.len() {
        let t = &tokens[i];
        if t.depth == depth && t.text.eq_ignore_ascii_case(keyword) && i + 1 < tokens.len() {
            if tokens[i + 1].text != "(" {
                return table(&tokens[i + 1]);
            }
            keyword = "FROM";
            depth += 1;
            i += 1;
        }
        i += 1;
    }
    String::new()
}
fn summarize_from(tokens: &[Token]) -> (String, String) {
    let operation = tokens[0].text.to_ascii_uppercase();
    let collection = match operation.as_str() {
        "SELECT" | "DELETE" => table_after(tokens, "FROM"),
        "INSERT" | "REPLACE" => table_after(tokens, "INTO"),
        "UPDATE" if tokens.len() > 3 && tokens[1].text.eq_ignore_ascii_case("OR") => {
            table(&tokens[3])
        }
        "UPDATE" if tokens.len() > 1 => table(&tokens[1]),
        "UPDATE" => String::new(),
        _ if tokens.len() > 2 && tokens[1].text.eq_ignore_ascii_case("TABLE") => table(&tokens[2]),
        _ => String::new(),
    };
    (operation, collection)
}
/// Go's dbtrace.Summarize: the operation and the table a statement works on.
pub fn summarize(query: &str) -> (String, String) {
    let tokens = tokens(query);
    if tokens.is_empty() {
        return ("QUERY".into(), String::new());
    }
    if tokens[0].text.eq_ignore_ascii_case("WITH") {
        for (i, t) in tokens.iter().enumerate().skip(1) {
            if t.depth == 0
                && ["SELECT", "INSERT", "UPDATE", "DELETE", "REPLACE"]
                    .iter()
                    .any(|k| t.text.eq_ignore_ascii_case(k))
            {
                return summarize_from(&tokens[i..]);
            }
        }
        return ("WITH".into(), String::new());
    }
    summarize_from(&tokens)
}
fn truncate(s: &str) -> &str {
    if s.len() <= MAX_QUERY_TEXT {
        return s;
    }
    let mut cut = MAX_QUERY_TEXT;
    while !s.is_char_boundary(cut) {
        cut -= 1;
    }
    &s[..cut]
}

struct Batch {
    parent: Ctx,
    system: &'static str,
    namespace: String,
    sql: String,
    size: usize,
    start: u64,
    busy: u64,
    error: Option<String>,
}
thread_local! {
    static OPEN: RefCell<Vec<(&'static str, String)>> = const { RefCell::new(Vec::new()) };
    static BATCHES: RefCell<Vec<Batch>> = const { RefCell::new(Vec::new()) };
}
fn end_batch(b: Batch) {
    let (operation, collection) = summarize(&b.sql);
    let mut attrs = vec![
        string("db.system.name", b.system),
        string("db.namespace", b.namespace.as_str()),
        string("db.operation.name", operation.as_str()),
        string("db.query.text", truncate(&b.sql)),
    ];
    let mut name = operation;
    if !collection.is_empty() {
        name = format!("{name} {collection}");
        attrs.push(string("db.collection.name", collection));
    }
    if b.size > 1 {
        attrs.push(int("db.operation.batch.size", b.size as i64));
    }
    finished(
        &b.parent,
        &name,
        CLIENT,
        b.start,
        b.start + b.busy,
        attrs,
        b.error,
    );
}
fn take_batches(keep: impl Fn(&Batch) -> bool) {
    let ended: Vec<Batch> = BATCHES.with(|b| {
        let mut b = b.borrow_mut();
        let (kept, ended): (Vec<_>, Vec<_>) = std::mem::take(&mut *b).into_iter().partition(&keep);
        *b = kept;
        ended
    });
    ended.into_iter().for_each(end_batch);
}
/// Ends the folded statements of this thread (its span is about to end).
pub fn end_batches() {
    take_batches(|_| false)
}
fn in_tx(system: &str, namespace: &str) -> bool {
    OPEN.with(|o| {
        o.borrow()
            .iter()
            .any(|(s, n)| *s == system && n == namespace)
    })
}
/// A transaction began: its consecutive identical statements fold into one span.
pub fn begin(system: &'static str, namespace: &str) {
    end_tx(system, namespace);
    OPEN.with(|o| o.borrow_mut().push((system, namespace.into())));
}
/// The transaction ended (committed or rolled back).
pub fn end_tx(system: &'static str, namespace: &str) {
    take_batches(|b| b.system != system || b.namespace != namespace);
    OPEN.with(|o| {
        o.borrow_mut()
            .retain(|(s, n)| *s != system || n != namespace)
    });
}
/// A statement that ran from `start` to `end` (ns). Only reported under a request or task
/// span that traces its statements; inside a transaction it folds into the previous span
/// when it repeats that span's statement.
pub fn record(
    system: &'static str,
    namespace: &str,
    sql: &str,
    start: u64,
    end: u64,
    error: Option<String>,
    rows: usize,
) {
    let Some(parent) = current().filter(Ctx::statements) else {
        return;
    };
    let busy = end.saturating_sub(start);
    if !in_tx(system, namespace) {
        end_batch(Batch {
            parent,
            system,
            namespace: namespace.into(),
            sql: sql.into(),
            size: rows,
            start,
            busy,
            error,
        });
        return;
    }
    let same = BATCHES.with(|b| {
        let mut b = b.borrow_mut();
        match b
            .iter_mut()
            .find(|b| b.system == system && b.namespace == namespace)
        {
            Some(open) if open.sql == sql && open.parent.parent_of() == parent.parent_of() => {
                open.size += 1;
                open.busy += busy;
                if error.is_some() {
                    open.error = error.clone();
                }
                true
            }
            _ => false,
        }
    });
    if same {
        return;
    }
    take_batches(|b| b.system != system || b.namespace != namespace);
    BATCHES.with(|b| {
        b.borrow_mut().push(Batch {
            parent,
            system,
            namespace: namespace.into(),
            sql: sql.into(),
            size: 1,
            start,
            busy,
            error,
        })
    });
}
/// Runs one statement of a store without hooks of its own (PostgreSQL and ClickHouse).
#[cfg_attr(not(feature = "pgch"), allow(dead_code))]
pub fn traced<T, E: std::fmt::Display>(
    system: &'static str,
    namespace: &str,
    sql: &str,
    rows: usize,
    run: impl FnOnce() -> Result<T, E>,
) -> Result<T, E> {
    if current().is_none() {
        return run();
    }
    let start = now();
    let result = run();
    record(
        system,
        namespace,
        sql,
        start,
        now(),
        result.as_ref().err().map(ToString::to_string),
        rows,
    );
    result
}

#[cfg(not(feature = "pgch"))]
pub use sqlite::{before_open, failure_text, hook, namespace};
#[cfg(not(feature = "pgch"))]
mod sqlite {
    use super::*;
    use rusqlite::trace::{TraceEvent, TraceEventCodes};
    use std::cell::Cell;

    thread_local! {
        static FAILED: RefCell<Option<(String, String)>> = const { RefCell::new(None) };
        static NAMESPACE: Cell<&'static str> = const { Cell::new("main") };
    }
    /// The database this thread locked last: a statement that fails to prepare is reported there.
    pub fn namespace(ns: &'static str) {
        NAMESPACE.with(|n| n.set(ns));
    }
    // An execute_batch statement keeps its separator.
    fn statement(sql: &str) -> &str {
        sql.trim().trim_end_matches(';').trim_end()
    }
    fn errstr(code: i32) -> String {
        // SAFETY: sqlite3_errstr returns a static string for any code.
        unsafe { std::ffi::CStr::from_ptr(rusqlite::ffi::sqlite3_errstr(code)) }
            .to_string_lossy()
            .into_owned()
    }
    // Go's modernc driver writes a failure as "<description>: <message> (<code>)".
    fn failure(code: i32, message: &str) -> String {
        format!("{}: {message} ({code})", errstr(code))
    }
    /// A SQLite error as Go's driver words it.
    pub fn failure_text(e: &rusqlite::Error) -> String {
        match e {
            rusqlite::Error::SqliteFailure(f, Some(message)) => failure(f.extended_code, message),
            rusqlite::Error::SqliteFailure(f, None) => {
                format!("{} ({})", errstr(f.extended_code), f.extended_code)
            }
            other => other.to_string(),
        }
    }
    fn on_log(code: i32, msg: &str) {
        if matches!(code & 0xff, 0 | 17 | 27 | 28 | 100 | 101) || current().is_none() {
            return;
        }
        if let Some(rest) = msg.strip_prefix("statement aborts at ")
            && let Some((_, rest)) = rest.split_once(": ")
            && let Some((message, sql)) = rest.rsplit_once("; [")
        {
            let sql = statement(sql.strip_suffix(']').unwrap_or(sql));
            FAILED.with(|f| f.replace(Some((sql.to_owned(), failure(code, message)))));
        } else if let Some((message, sql)) = msg.split_once(" in \"") {
            let sql = statement(sql.strip_suffix('"').unwrap_or(sql));
            let at = now();
            let ns = NAMESPACE.with(Cell::get);
            record("sqlite", ns, sql, at, at, Some(failure(code, message)), 0);
        }
    }
    fn on_trace(namespace: &'static str, event: TraceEvent<'_>) {
        let TraceEvent::Profile(stmt, elapsed) = event else {
            return;
        };
        if current().is_none() {
            FAILED.with(|f| f.take());
            return;
        }
        let text = stmt.sql();
        let sql = statement(&text);
        // PRAGMA optimize runs statements of its own, which Go's driver-level tracing never sees.
        if sql.contains("'main'.sqlite_stat") || sql.starts_with("ANALYZE \"main\".") {
            return;
        }
        let keyword = sql
            .trim_start()
            .split(|c: char| !c.is_ascii_alphabetic())
            .next()
            .unwrap_or_default()
            .to_ascii_uppercase();
        match keyword.as_str() {
            "BEGIN" => begin("sqlite", namespace),
            "COMMIT" | "END" | "ROLLBACK" => end_tx("sqlite", namespace),
            "SAVEPOINT" | "RELEASE" => {}
            _ => {
                let error = FAILED
                    .with(|f| f.take())
                    .filter(|(failed, _)| failed == sql)
                    .map(|f| f.1);
                let end = now();
                record(
                    "sqlite",
                    namespace,
                    sql,
                    end.saturating_sub(elapsed.as_nanos() as u64),
                    end,
                    error,
                    0,
                );
            }
        }
    }
    fn main_trace(event: TraceEvent<'_>) {
        on_trace("main", event)
    }
    fn telemetry_trace(event: TraceEvent<'_>) {
        on_trace("telemetry", event)
    }
    /// SQLite takes its error log before the first connection opens.
    pub fn before_open() {
        static LOG: std::sync::Once = std::sync::Once::new();
        if crate::monitoring::enabled() {
            LOG.call_once(|| {
                // SAFETY: runs before any connection exists; the callback makes no SQLite call.
                let _ = unsafe { rusqlite::trace::config_log(Some(on_log)) };
            });
        }
    }
    /// Reports the statements of a SQLite database (`telemetry` or `main`).
    pub fn hook(db: &rusqlite::Connection, telemetry: bool) {
        if !crate::monitoring::enabled() {
            return;
        }
        db.trace_v2(
            TraceEventCodes::SQLITE_TRACE_PROFILE,
            Some(if telemetry {
                telemetry_trace
            } else {
                main_trace
            }),
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn statements_are_named_like_go() {
        for (sql, op, table) in [
            ("SELECT id FROM users WHERE id = ?", "SELECT", "users"),
            ("select * from (select 1 from x) y", "SELECT", "x"),
            (
                "WITH a AS (SELECT 1) DELETE FROM pages WHERE id IN a",
                "DELETE",
                "pages",
            ),
            ("WITH a AS (SELECT 1)", "WITH", ""),
            (
                "INSERT OR REPLACE INTO \"slo_buckets\" (a) VALUES (?)",
                "INSERT",
                "slo_buckets",
            ),
            ("UPDATE OR IGNORE pages SET a=1", "UPDATE", "pages"),
            ("UPDATE pages SET a=1", "UPDATE", "pages"),
            ("CREATE TABLE t (a)", "CREATE", "t"),
            ("PRAGMA optimize", "PRAGMA", ""),
            ("-- note\n/* x */ delete FROM `logs`", "DELETE", "logs"),
            ("", "QUERY", ""),
            ("SELECT 'from x' FROM y", "SELECT", "y"),
        ] {
            assert_eq!(summarize(sql), (op.to_owned(), table.to_owned()), "{sql}");
        }
        assert_eq!(truncate(&"é".repeat(1500)).len(), 2048);
    }
}
