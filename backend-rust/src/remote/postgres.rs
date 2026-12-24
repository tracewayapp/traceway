use super::*;
use crate::monitoring::sql::{Database, begin, end_transaction, traced};
use libpq::{Format, Status};
use std::ffi::CString;
use std::time::{Duration, Instant};

// An error of the connection and not of the statement: ingest answers it with 503 and Retry-After.
pub const UNAVAILABLE: &str = "postgres unavailable";

static DATABASE: Database = Database {
    system: "postgresql",
    name: std::borrow::Cow::Borrowed("main"),
};

const LEDGER: &str = "schema_migrations";

/// golang-migrate's database.GenerateAdvisoryLockId for one of its version tables.
fn migrate_lock(schema: &str, table: &str, database: &str) -> u32 {
    let mut crc = flate2::Crc::new();
    crc.update(format!("{schema}\0{table}\0{database}").as_bytes());
    crc.sum().wrapping_mul(1_486_364_155)
}

// How long the server may take over a statement of a lookup, and how long a lookup waits for the server.
const LOOKUP: Duration = Duration::from_secs(1);
const LOOKUP_ANSWER: Duration = Duration::from_secs(2);

static GAVE_UP: std::sync::Mutex<Option<Instant>> = std::sync::Mutex::new(None);

/// Whether a lookup has found the server stuck since `then`.
pub fn gave_up_since(then: Instant) -> bool {
    crate::unwind::Lock::guard(&GAVE_UP).is_some_and(|at| at > then)
}

#[derive(Clone, Copy, PartialEq)]
pub enum Role {
    Writer,
    Reader,
    /// Reads what an upload cannot go on without, and gives up on a server that is stuck.
    Lookup,
}

pub struct Store {
    conn: libpq::Connection,
    role: Role,
    /// A statement was given up on, so its answer may still come.
    stuck: Cell<bool>,
    /// Inside a transaction, which a new session knows nothing of.
    begun: Cell<bool>,
    shared: Cell<bool>,
    pub last: Cell<i64>,
}
/// Runs `dial` unless the server was unreachable a moment ago: one caller a second then tries it and the
/// others fail at once, instead of each waiting out the connect timeout. A server that refuses costs
/// nobody any time, and is asked by everyone, so the first request after a restart finds it back.
fn reach<T>(dial: impl FnOnce() -> Result<T>) -> Result<T> {
    const REFUSED: Duration = Duration::from_millis(500);
    static DOWN: std::sync::Mutex<Option<Instant>> = std::sync::Mutex::new(None);
    {
        let mut down = crate::unwind::Lock::guard(&DOWN);
        if let Some(since) = down.as_mut() {
            if since.elapsed() < Duration::from_secs(1) {
                return Err(failure(format!(
                    "{UNAVAILABLE}: the last attempt to connect failed"
                )));
            }
            *since = Instant::now();
        }
    }
    let started = Instant::now();
    let result = dial();
    *crate::unwind::Lock::guard(&DOWN) =
        (result.is_err() && started.elapsed() > REFUSED).then(Instant::now);
    result
}
impl Store {
    /// A session as it is, with no migrations: the writer after its connection was lost, or a reader.
    pub fn connect(role: Role) -> Result<Self> {
        reach(|| Self::dial(role))
    }
    fn dial(role: Role) -> Result<Self> {
        let patience = if role == Role::Lookup { "2" } else { "10" };
        let mut opts = vec![
            ("host", setting("POSTGRES_HOST", "localhost")),
            ("port", setting("POSTGRES_PORT", "5432")),
            ("user", setting("POSTGRES_USERNAME", "traceway")),
            ("password", setting("POSTGRES_PASSWORD", "")),
            ("dbname", setting("POSTGRES_DATABASE", "traceway")),
            ("sslmode", setting("POSTGRES_SSLMODE", "disable")),
            ("application_name", "traceway".into()),
            // A server that vanished without closing the connection must not hold a session for the
            // kernel's quarter of an hour.
            ("connect_timeout", patience.into()),
            ("keepalives_idle", "30".into()),
            ("keepalives_interval", "10".into()),
            ("keepalives_count", "3".into()),
            ("tcp_user_timeout", "60000".into()),
        ];
        // Without a file libpq looks for one in the home directory and refuses to connect.
        if setting("POSTGRES_SSLMODE", "").starts_with("verify-")
            && setting("PGSSLROOTCERT", "").is_empty()
            && let Some(file) = openssl_probe::probe()
                .cert_file
                .and_then(|file| file.into_os_string().into_string().ok())
        {
            opts.push(("sslrootcert", file));
        }
        let conn = libpq::Connection::with_params(
            &opts.iter().map(|(k, v)| (*k, v.as_str())).collect(),
            false,
        )
        .map_err(|e| failure(format!("{UNAVAILABLE}: {e}")))?;
        let db = Self {
            conn,
            role,
            stuck: Cell::new(false),
            begun: Cell::new(false),
            shared: Cell::new(false),
            last: Cell::new(0),
        };
        db.settle()?;
        Ok(db)
    }
    fn settle(&self) -> Result<()> {
        let set = |sql: &str| Self::check(self.conn.exec(sql)).map_err(|e| self.lost(e));
        set("SET TIME ZONE 'UTC'")?;
        if self.role != Role::Writer {
            set("SET default_transaction_read_only = on")?;
        }
        if self.role == Role::Lookup {
            set(&format!("SET statement_timeout = {}", LOOKUP.as_millis()))?;
        }
        if self.shared.get() {
            set("SET lock_timeout = '3s'")?;
        }
        Ok(())
    }
    /// For a server that is about to answer requests: stops waiting for another session's lock after three
    /// seconds. Every write goes through this one session, so a peer that froze in a transaction would hold
    /// all of them up, where in Go it holds up the requests that need its rows. Migrations and backfills
    /// run before and wait for a peer's.
    pub fn share(&self) -> Result<()> {
        self.shared.set(true);
        self.settle()
    }
    /// Opens the session again if a statement has just found it closed, as database/sql does: a session
    /// can die between the check when it was taken and its first statement. Only for a statement that
    /// may run twice, since the server may have run it before the connection was lost.
    fn renewed(&self) -> bool {
        if self.stuck.get()
            || self.begun.get()
            || self.conn.status() == libpq::connection::Status::Ok
        {
            return false;
        }
        reach(|| {
            self.conn.reset();
            self.settle()
        })
        .is_ok()
    }
    /// False once the server has closed the session, which reading its goodbye finds out.
    pub fn alive(&self) -> bool {
        !self.stuck.get()
            && (0..2).all(|_| self.conn.consume_input().is_ok())
            && self.conn.status() == libpq::connection::Status::Ok
    }
    /// Runs the migrations of both stores under the lock golang-migrate takes, so a Go server that
    /// starts on the same database never migrates at the same time.
    ///
    /// Go migrates ClickHouse first and lets go of the lock before PostgreSQL, so on two empty stores
    /// one may be migrated and the other not yet. That gets a minute before it counts as a mistake.
    pub fn migrate(&self, ch: &clickhouse::Store) -> anyhow::Result<()> {
        let since = Instant::now();
        while !self.try_migrate(ch)? {
            anyhow::ensure!(
                since.elapsed() < Duration::from_secs(60),
                "Only one of PostgreSQL and ClickHouse has a migration history. Check both database names before upgrading"
            );
            std::thread::sleep(Duration::from_millis(250));
        }
        Ok(())
    }
    /// False, with nothing changed, when only one of the stores has been migrated.
    fn try_migrate(&self, ch: &clickhouse::Store) -> anyhow::Result<bool> {
        let upgrade = setting("RUST_ALLOW_SCHEMA_UPGRADE", "") == "true";
        self.command("BEGIN")?;
        // One transaction keeps the core and extension ledgers together. Its
        // locks are released on error, including a failed ClickHouse migration.
        let result = (|| {
            self.lock_ledger(LEDGER)?;
            self.command("SELECT pg_advisory_xact_lock(824737010)")?;
            let telemetry = ch.preflight(upgrade)?;
            if !upgrade && (self.applied(LEDGER)? == 0) != (telemetry == 0) {
                self.command("ROLLBACK")?;
                return Ok(false);
            }
            self.migrate_set(LEDGER, crate::PG, upgrade)?;
            for set in crate::ext::pg_migrations() {
                self.lock_ledger(set.table)?;
                self.migrate_set(set.table, set.files, upgrade)?;
            }
            ch.migrate(telemetry)?;
            self.command("COMMIT")?;
            Ok(true)
        })();
        if result.is_err() {
            self.rollback();
        }
        result
    }
    fn lock_ledger(&self, table: &str) -> anyhow::Result<()> {
        let names: String = self
            .query(
                "SELECT current_schema() || '|' || current_database()",
                vec![],
            )?
            .first()
            .ok_or(Error::QueryReturnedNoRows)?
            .get(0)?;
        let (schema, database) = names.split_once('|').unwrap_or(("public", &names));
        let lock = migrate_lock(schema, table, database);
        self.command(&format!("SELECT pg_advisory_xact_lock({lock})"))?;
        Ok(())
    }
    fn migrate_set(
        &self,
        table: &str,
        files: &[(&str, &str)],
        upgrade: bool,
    ) -> anyhow::Result<()> {
        let applied = self.applied(table)?;
        let target = migration_target(table, files, applied, upgrade)?;
        for &(name, sql) in files {
            let version = migration_version(name)?;
            if version > applied && version <= target {
                self.command(sql)
                    .map_err(|e| anyhow::anyhow!("{table}/{name}: {e}"))?;
                self.command(&format!("DELETE FROM {table}"))?;
                self.command(&format!("INSERT INTO {table} VALUES ({version},false)"))?;
            }
        }
        Ok(())
    }
    /// The version a ledger is at, which is created when missing.
    fn applied(&self, table: &str) -> anyhow::Result<i64> {
        anyhow::ensure!(
            !table.is_empty()
                && table
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'_'),
            "invalid migration table name: {table}"
        );
        let db = self;
        db.command(&format!(
            "CREATE TABLE IF NOT EXISTS {table}(version bigint PRIMARY KEY,dirty boolean NOT NULL)"
        ))?;
        let current = db.query(&format!("SELECT version,dirty FROM {table}"), vec![])?;
        anyhow::ensure!(
            current.len() <= 1,
            "Multiple PostgreSQL versions in {table}"
        );
        let Some(row) = current.first() else {
            return Ok(0);
        };
        anyhow::ensure!(
            !row.get::<_, bool>(1)?,
            "Postgres migrations ({table}) are dirty"
        );
        Ok(row.get(0)?)
    }
    /// The error of a statement, marked as worth a retry when it is the connection that failed.
    fn lost(&self, e: Error) -> Error {
        let given_up = self.stuck.get()
            || self.role == Role::Lookup && e.to_string().contains("statement timeout");
        if given_up {
            *crate::unwind::Lock::guard(&GAVE_UP) = Some(Instant::now());
        }
        if self.conn.status() == libpq::connection::Status::Ok && !given_up {
            e
        } else {
            failure(format!("{UNAVAILABLE}: {e}"))
        }
    }
    fn check(result: libpq::PQResult) -> Result<libpq::PQResult> {
        if matches!(result.status(), Status::CommandOk | Status::TuplesOk) {
            Ok(result)
        } else {
            // lib/pq, Go's driver, writes an error as its primary message after "pq: ".
            let primary = result
                .error_field(libpq::result::ErrorField::MessagePrimary)
                .ok()
                .flatten()
                .map(|m| format!("pq: {m}"));
            Err(failure(primary.unwrap_or_else(|| {
                result
                    .error_message()
                    .ok()
                    .flatten()
                    .unwrap_or_else(|| "Postgres query failed".into())
            })))
        }
    }
    pub fn rollback(&self) {
        self.begun.set(false);
        if !self.stuck.get() && self.conn.transaction_status() != libpq::transaction::Status::Idle {
            let _ = self.command("ROLLBACK");
        }
    }
    pub fn command(&self, sql: &str) -> Result<()> {
        match sql {
            "BEGIN" => {
                begin(&DATABASE);
                let mut result = Self::check(self.conn.exec(sql));
                if result.is_err() && self.renewed() {
                    result = Self::check(self.conn.exec(sql));
                }
                self.begun.set(result.is_ok());
                return result.map(|_| ()).map_err(|e| self.lost(e));
            }
            "COMMIT" | "ROLLBACK" => {
                end_transaction(&DATABASE);
                self.begun.set(false);
            }
            _ => {
                return traced(&DATABASE, sql, 0, || {
                    Self::check(self.conn.exec(sql))
                        .map(|_| ())
                        .map_err(|e| self.lost(e))
                });
            }
        }
        Self::check(self.conn.exec(sql))
            .map(|_| ())
            .map_err(|e| self.lost(e))
    }
    fn run(&self, sql: &str, args: Vec<Value>) -> Result<libpq::PQResult> {
        let statement = placeholders(sql, |n, _| format!("${n}"));
        let args = args
            .into_iter()
            .map(|v| match v {
                Value::Null => Ok(None),
                Value::Text(s) => CString::new(s).map(Some),
                Value::Integer(i) => CString::new(i.to_string()).map(Some),
                Value::Real(x) => CString::new(x.to_string()).map(Some),
                Value::Blob(b) => CString::new(format!("\\x{}", hex::encode(b))).map(Some),
            })
            .collect::<std::result::Result<Vec<_>, _>>()
            .map_err(failure)?;
        let values: Vec<_> = args
            .iter()
            .map(|v| v.as_ref().map(|s| s.as_bytes_with_nul()))
            .collect();
        traced(&DATABASE, &statement, 0, || {
            let send = || {
                if self.role == Role::Lookup {
                    self.answer(&statement, &values)
                } else {
                    Self::check(
                        self.conn
                            .exec_params(&statement, &[], &values, &[], Format::Text),
                    )
                }
            };
            let mut result = send();
            if result.is_err() && self.role != Role::Writer && self.renewed() {
                result = send();
            }
            result.map_err(|e| self.lost(e))
        })
    }
    /// What exec_params does, for a caller that cannot wait for a server that does not answer.
    fn answer(&self, statement: &str, values: &[Option<&[u8]>]) -> Result<libpq::PQResult> {
        let until = Instant::now() + LOOKUP_ANSWER;
        self.conn
            .send_query_params(statement, &[], values, &[], Format::Text)
            .map_err(failure)?;
        loop {
            self.conn.consume_input().map_err(failure)?;
            if !self.conn.is_busy() {
                break;
            }
            let left = until.saturating_duration_since(Instant::now());
            if left.is_zero() {
                self.stuck.set(true);
                return Err(failure("the server did not answer"));
            }
            let mut socket = libc::pollfd {
                fd: self.conn.socket().map_err(failure)?,
                events: libc::POLLIN,
                revents: 0,
            };
            // SAFETY: one valid descriptor, borrowed for the call.
            unsafe { libc::poll(&mut socket, 1, left.as_millis().max(1) as i32) };
        }
        let mut result = None;
        while let Some(part) = self.conn.result() {
            result = Some(part);
        }
        Self::check(result.ok_or_else(|| failure("no answer"))?)
    }
    pub fn execute(&self, sql: &str, args: Vec<Value>) -> Result<usize> {
        let generated = sql
            .strip_prefix("INSERT INTO ")
            .and_then(|s| s.split_once('('))
            .is_some_and(|(table, _)| {
                matches!(
                    table.trim(),
                    "users"
                        | "organizations"
                        | "synthetic_checks"
                        | "notification_rules"
                        | "notification_channels"
                        | "check_incidents"
                        | "saved_filters"
                )
            });
        if generated {
            let result = self.run(&format!("{sql} RETURNING id"), args)?;
            let id = result.value(0, 0).ok_or(Error::QueryReturnedNoRows)?;
            self.last.set(
                std::str::from_utf8(id)
                    .map_err(failure)?
                    .parse()
                    .map_err(failure)?,
            );
            Ok(1)
        } else {
            Ok(self.run(sql, args)?.cmd_tuples().unwrap_or(0))
        }
    }
    pub fn query(&self, sql: &str, args: Vec<Value>) -> Result<Vec<Row>> {
        let r = self.run(sql, args)?;
        let names: Arc<Vec<String>> = Arc::new(
            (0..r.nfields())
                .map(|i| r.field_name(i).ok().flatten().unwrap_or_default())
                .collect(),
        );
        (0..r.ntuples())
            .map(|row| {
                let values = (0..r.nfields())
                    .map(|col| {
                        let Some(raw) = r.value(row, col) else {
                            return Ok(Value::Null);
                        };
                        let s = std::str::from_utf8(raw).map_err(failure)?;
                        Ok(match r.field_type(col) {
                            16 => Value::Integer((s == "t") as i64),
                            20 | 21 | 23 => Value::Integer(s.parse().map_err(failure)?),
                            700 | 701 | 1700 => Value::Real(s.parse().map_err(failure)?),
                            1184 | 1114 => Value::Text(crate::display_date(
                                s.trim_end_matches("+00").to_owned(),
                            )),
                            _ => Value::Text(s.into()),
                        })
                    })
                    .collect::<Result<Vec<_>>>()?;
                Ok(Row {
                    names: names.clone(),
                    values,
                })
            })
            .collect()
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn migrations_take_the_lock_golang_migrate_takes() {
        assert_eq!(
            super::migrate_lock("public", super::LEDGER, "traceway"),
            3_115_116_942
        );
    }
}
