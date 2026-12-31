//! A session of the main database, in PostgreSQL.

mod dial;
mod statements;
mod values;

use std::{
    borrow::Cow,
    cell::{Cell, RefCell},
    ffi::CStr,
    fmt,
    sync::Mutex,
    time::{Duration, Instant},
};

use libpq::{Format, PQResult, Status, connection, result::ErrorField, transaction};
use rusqlite::{Error, Result, types::Value};
use statements::{Statement, Statements, reads_whole_rows};

use super::{Failure, failure, statement::Row};
use crate::{
    monitoring::sql::{self, Database},
    unwind::Lock,
};

static DATABASE: Database = Database {
    system: "postgresql",
    name: Cow::Borrowed("main"),
};

/// How long the server may take over a statement of a lookup, and how long a lookup waits for it.
const LOOKUP_LIMIT: Duration = Duration::from_secs(1);
const LOOKUP_PATIENCE: Duration = Duration::from_secs(2);

/// A lock that was not free in time, a deadlock and a failed serialization.
const MAY_PASS: &[&str] = &["55P03", "40P01", "40001"];
/// The statement ran into `statement_timeout`.
const QUERY_CANCELED: &str = "57014";

static GAVE_UP: Mutex<Option<Instant>> = Mutex::new(None);

/// Whether a lookup has found the server stuck since `then`.
pub fn gave_up_since(then: Instant) -> bool {
    GAVE_UP.guard().is_some_and(|at| at > then)
}

fn unavailable(error: impl fmt::Display) -> Error {
    Failure {
        message: format!("postgres unavailable: {error}"),
        is_transient: true,
        ..Failure::default()
    }
    .into()
}

#[derive(Clone, Copy, PartialEq)]
pub enum Role {
    /// Migrates, and waits for other servers that do.
    Owner,
    Writer,
    Reader,
    /// Reads what an upload cannot go on without, and gives up on a server that is stuck.
    Lookup,
}

pub struct Store {
    session: libpq::Connection,
    role: Role,
    /// A statement was given up on, so its answer may still come.
    is_stuck: Cell<bool>,
    /// Inside a transaction, which a new session knows nothing of.
    in_transaction: Cell<bool>,
    statements: RefCell<Statements>,
    /// Evicted or outdated prepared statements waiting to be deallocated outside a transaction.
    pending_deallocates: RefCell<Vec<String>>,
}

impl Store {
    /// A session with the database as it is.
    pub fn connect(role: Role) -> Result<Self> {
        dial::reach(|| {
            let store = Self {
                session: dial::session(role)?,
                role,
                is_stuck: Cell::default(),
                in_transaction: Cell::default(),
                statements: RefCell::default(),
                pending_deallocates: RefCell::default(),
            };
            store.set_up()?;
            Ok(store)
        })
    }

    fn set_up(&self) -> Result<()> {
        self.set("SET TIME ZONE 'UTC'")?;
        // A peer that froze in a transaction must not hold up every writer.
        if self.role == Role::Writer {
            self.set("SET lock_timeout = '3s'")?;
        }
        if self.is_read_only() {
            self.set("SET default_transaction_read_only = on")?;
        }
        if self.role == Role::Lookup {
            let limit = LOOKUP_LIMIT.as_millis();
            self.set(&format!("SET statement_timeout = {limit}"))?;
        }
        Ok(())
    }

    fn is_read_only(&self) -> bool {
        matches!(self.role, Role::Reader | Role::Lookup)
    }

    /// Opens the session again if a statement has just found it closed: it can die between the check when
    /// it was taken and its first statement. Only for a statement that may run twice, since the server may
    /// have run it before the connection was lost.
    fn renewed(&self) -> bool {
        if self.is_stuck.get() || self.in_transaction.get() || self.is_connected() {
            return false;
        }
        let renewed = dial::reach(|| {
            self.session.reset();
            self.statements.borrow_mut().clear();
            self.pending_deallocates.borrow_mut().clear();
            self.set_up()
        });
        if renewed.is_err() {
            // A reset connection whose SET statements failed must not return to the pool unconfigured.
            self.is_stuck.set(true);
        }
        renewed.is_ok()
    }

    fn is_connected(&self) -> bool {
        self.session.status() == connection::Status::Ok
    }

    /// False once the server has closed the session, which reading its goodbye finds out.
    pub fn alive(&self) -> bool {
        !self.is_stuck.get()
            && (0..2).all(|_| self.session.consume_input().is_ok())
            && self.is_connected()
    }

    pub fn begin(&self) -> Result<()> {
        sql::begin(&DATABASE);
        let mut result = self.set("BEGIN");
        if result.is_err() && self.renewed() {
            result = self.set("BEGIN");
        }
        self.in_transaction.set(result.is_ok());
        result
    }

    pub fn commit(&self) -> Result<()> {
        // The server would answer COMMIT by undoing it, and report no error.
        if self.session.transaction_status() == transaction::Status::InError {
            self.rollback();
            return Err(failure("a statement of the transaction failed"));
        }
        sql::end_transaction(&DATABASE);
        self.in_transaction.set(false);
        let result = self.set("COMMIT");
        if result.is_ok() {
            self.flush_deallocates();
        }
        result
    }

    /// Undoes an open transaction, if there is one. When that fails, the session is lost and the
    /// transaction with it.
    pub fn rollback(&self) {
        sql::end_transaction(&DATABASE);
        self.in_transaction.set(false);
        if !self.is_stuck.get() && self.session.transaction_status() != transaction::Status::Idle {
            drop(self.set("ROLLBACK"));
        }
        self.flush_deallocates();
    }

    /// Runs a statement without arguments or a result.
    pub fn command(&self, sql: &str) -> Result<()> {
        sql::traced(&DATABASE, sql, 0, || self.set(sql))
    }

    /// Runs a statement of the session itself, which is not reported.
    fn set(&self, sql: &str) -> Result<()> {
        let result = self.ask(|session| session.send_query(sql));
        result
            .and_then(checked)
            .map(drop)
            .map_err(|e| self.classify(e))
    }

    /// Runs a statement and tells how many rows it changed.
    pub fn execute(&self, sql: &str, args: Vec<Value>) -> Result<usize> {
        Ok(self.run(sql, args)?.cmd_tuples().unwrap_or(0))
    }

    pub fn query(&self, sql: &str, args: Vec<Value>) -> Result<Vec<Row>> {
        values::rows(&self.run(sql, args)?)
    }

    fn run(&self, sql: &str, args: Vec<Value>) -> Result<PQResult> {
        let args = values::arguments(args)?;
        let args: Vec<_> = args
            .iter()
            .map(|arg| arg.as_deref().map(CStr::to_bytes_with_nul))
            .collect();
        let (statement, is_repeated) = self.statements.borrow_mut().find(sql);
        let text = statement.text.clone();
        sql::traced(&DATABASE, &text, 0, || {
            let mut result = self.send(sql, statement, is_repeated, &args);
            if result.is_err() && self.is_read_only() && self.renewed() {
                result = self.send_text(&text, &args);
            }
            result.map_err(|e| self.classify(e))
        })
    }

    fn send(
        &self,
        sql: &str,
        mut statement: Statement,
        is_repeated: bool,
        args: &[Option<&[u8]>],
    ) -> Result<PQResult> {
        // The server refuses a prepared statement whose result has got other columns since. That would
        // end a transaction, while a statement outside one can just be sent again.
        if self.in_transaction.get() && reads_whole_rows(sql) {
            return self.send_text(&statement.text, args);
        }
        if !is_repeated {
            let result = self.send_text(&statement.text, args)?;
            self.keep(sql, statement);
            return Ok(result);
        }
        let name = match &statement.name {
            Some(name) => name.clone(),
            None => {
                let name = self.statements.borrow_mut().new_name();
                checked(
                    self.ask(|session| session.send_prepare(Some(&name), &statement.text, &[]))?,
                )?;
                statement.name = Some(name.clone());
                self.keep(sql, statement.clone());
                name
            }
        };
        let result =
            self.ask(|session| session.send_query_prepared(Some(&name), args, &[], Format::Text))?;
        if is_outdated(&result) {
            self.statements.borrow_mut().forget(sql);
            self.deallocate(&name);
            if !self.in_transaction.get() {
                return self.send_text(&statement.text, args);
            }
        }
        checked(result)
    }

    fn send_text(&self, text: &str, args: &[Option<&[u8]>]) -> Result<PQResult> {
        checked(self.ask(|session| session.send_query_params(text, &[], args, &[], Format::Text))?)
    }

    fn keep(&self, sql: &str, statement: Statement) {
        let gone = self.statements.borrow_mut().keep(sql, statement);
        if let Some(name) = gone {
            self.deallocate(&name);
        }
    }

    /// Without it, the server keeps the statement until the session ends, and that is all.
    /// Running DEALLOCATE inside an active transaction risks aborting it on any error, so defer
    /// until the session is idle outside a transaction.
    fn deallocate(&self, name: &str) {
        if self.in_transaction.get() {
            self.pending_deallocates.borrow_mut().push(name.to_owned());
            return;
        }
        drop(self.set(&format!("DEALLOCATE {name}")));
    }

    fn flush_deallocates(&self) {
        if self.is_stuck.get() || self.in_transaction.get() {
            return;
        }
        if self.session.transaction_status() != transaction::Status::Idle {
            return;
        }
        let pending = std::mem::take(&mut *self.pending_deallocates.borrow_mut());
        for name in pending {
            if self.is_stuck.get() || !self.is_connected() {
                break;
            }
            drop(self.set(&format!("DEALLOCATE {name}")));
        }
    }

    /// Sends a request and waits for its answer. A lookup gives up on a server that does not answer.
    fn ask(
        &self,
        send: impl FnOnce(&libpq::Connection) -> libpq::errors::Result,
    ) -> Result<PQResult> {
        send(&self.session).map_err(failure)?;
        if self.role == Role::Lookup {
            self.wait_impatiently()?;
        }
        let mut last = None;
        while let Some(result) = self.session.result() {
            last = Some(result);
        }
        last.ok_or_else(|| failure("no answer"))
    }

    fn wait_impatiently(&self) -> Result<()> {
        let until = Instant::now() + LOOKUP_PATIENCE;
        loop {
            self.session.consume_input().map_err(failure)?;
            if !self.session.is_busy() {
                return Ok(());
            }
            let left = until.saturating_duration_since(Instant::now());
            if left.is_zero() {
                self.is_stuck.set(true);
                return Err(failure("the server did not answer"));
            }
            self.wait_for_input(left)?;
        }
    }

    #[expect(unsafe_code)]
    fn wait_for_input(&self, timeout: Duration) -> Result<()> {
        let mut socket = libc::pollfd {
            fd: self.session.socket().map_err(failure)?,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: one valid descriptor, borrowed for the call.
        unsafe { libc::poll(&mut socket, 1, timeout.as_millis().max(1) as i32) };
        Ok(())
    }

    /// Marks the error of a statement as worth a retry when it is the connection that failed.
    fn classify(&self, error: Error) -> Error {
        let timed_out = Failure::of(&error).is_some_and(|failure| failure.is_over_limit);
        let gave_up = self.is_stuck.get() || self.role == Role::Lookup && timed_out;
        if gave_up {
            *GAVE_UP.guard() = Some(Instant::now());
        }
        if gave_up || !self.is_connected() {
            unavailable(error)
        } else {
            error
        }
    }
}

fn checked(result: PQResult) -> Result<PQResult> {
    if matches!(result.status(), Status::CommandOk | Status::TuplesOk) {
        return Ok(result);
    }
    let primary = result
        .error_field(ErrorField::MessagePrimary)
        .ok()
        .flatten();
    let message = primary
        .map(String::from)
        .or_else(|| result.error_message().ok().flatten());
    Err(Failure {
        message: message.unwrap_or_else(|| "the statement failed".into()),
        is_transient: has_state(&result, MAY_PASS),
        is_over_limit: has_state(&result, &[QUERY_CANCELED]),
        ..Failure::default()
    }
    .into())
}

/// By its code, because the server may speak any language.
fn has_state(result: &PQResult, states: &[&str]) -> bool {
    let state = result.error_field(ErrorField::Sqlstate).ok().flatten();
    state.is_some_and(|state| states.contains(&state))
}

/// Whether the server no longer has the plan of a prepared statement, or its result has other columns
/// than when it was prepared. Neither has run.
fn is_outdated(result: &PQResult) -> bool {
    const FEATURE_NOT_SUPPORTED: &str = "0A000";
    const INVALID_STATEMENT_NAME: &str = "26000";
    has_state(result, &[FEATURE_NOT_SUPPORTED, INVALID_STATEMENT_NAME])
}
