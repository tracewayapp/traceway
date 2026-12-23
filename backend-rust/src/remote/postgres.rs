use super::*;
use libpq::{Format, Status};
use std::ffi::CString;
use std::time::{Duration, Instant};

// An error of the connection and not of the statement: ingest answers it with 503 and Retry-After.
pub const UNAVAILABLE: &str = "postgres unavailable";

/// golang-migrate's database.GenerateAdvisoryLockId for its default migrations table.
fn migrate_lock(schema: &str, database: &str) -> u32 {
    let mut crc = flate2::Crc::new();
    crc.update(format!("{schema}\0schema_migrations\0{database}").as_bytes());
    crc.sum().wrapping_mul(1_486_364_155)
}

pub struct Store {
    conn: libpq::Connection,
    pub last: Cell<i64>,
}
impl Store {
    /// A session as it is, with no migrations: the writer after its connection was lost, or a reader.
    ///
    /// While the server is unreachable one caller a second tries it and the others fail at once, so
    /// requests are refused quickly instead of each waiting out the connect timeout.
    pub fn connect(read_only: bool) -> Result<Self> {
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
        let result = Self::dial(read_only);
        *crate::unwind::Lock::guard(&DOWN) = result.is_err().then(Instant::now);
        result
    }
    fn dial(read_only: bool) -> Result<Self> {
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
            ("connect_timeout", "10".into()),
            ("keepalives_idle", "30".into()),
            ("keepalives_interval", "10".into()),
            ("keepalives_count", "3".into()),
            ("tcp_user_timeout", "60000".into()),
        ];
        // lib/pq verifies against the system's authorities unless PGSSLROOTCERT names others; libpq
        // refuses to connect without a file in the home directory.
        if setting("POSTGRES_SSLMODE", "").starts_with("verify-")
            && setting("PGSSLROOTCERT", "").is_empty()
            && let Some(file) = crate::egress::root_file()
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
            last: Cell::new(0),
        };
        db.command("SET TIME ZONE 'UTC'")?;
        if read_only {
            db.command("SET default_transaction_read_only = on")?;
        }
        Ok(db)
    }
    /// Stops waiting for another session's lock after three seconds. Every write of this process goes
    /// through one session, so a peer that froze in a transaction would hold all of them up, where in
    /// Go it holds up the requests that need its rows.
    pub fn bound_waits(&self) -> Result<()> {
        self.command("SET lock_timeout = '3s'")
    }
    /// False once the server has closed the session, which reading its goodbye finds out.
    pub fn alive(&self) -> bool {
        (0..2).all(|_| self.conn.consume_input().is_ok())
            && self.conn.status() == libpq::connection::Status::Ok
    }
    /// Runs the migrations of both stores under the lock golang-migrate takes, so a Go server that
    /// starts on the same database never migrates at the same time.
    pub fn migrate(&self, ch: &clickhouse::Store) -> anyhow::Result<()> {
        let names: String = self
            .query(
                "SELECT current_schema() || '|' || current_database()",
                vec![],
            )?
            .first()
            .ok_or(Error::QueryReturnedNoRows)?
            .get(0)?;
        let (schema, database) = names.split_once('|').unwrap_or(("public", &names));
        let lock = migrate_lock(schema, database);
        let upgrade = setting("RUST_ALLOW_SCHEMA_UPGRADE", "") == "true";
        self.command("BEGIN")?;
        // One transaction keeps the core and extension ledgers together. Its
        // locks are released on error, including a failed ClickHouse migration.
        let result = (|| {
            self.command(&format!("SELECT pg_advisory_xact_lock({lock})"))?;
            self.command("SELECT pg_advisory_xact_lock(824737010)")?;
            let telemetry = ch.preflight(upgrade)?;
            let main = self.migrate_set("schema_migrations", crate::PG, upgrade)?;
            anyhow::ensure!(
                upgrade || (main == 0) == (telemetry == 0),
                "Only one of PostgreSQL and ClickHouse has a migration history. Check both database names before upgrading"
            );
            for set in crate::ext::pg_migrations() {
                self.migrate_set(set.table, set.files, upgrade)?;
            }
            ch.migrate(telemetry)?;
            self.command("COMMIT")?;
            Ok(())
        })();
        if result.is_err() {
            self.rollback();
        }
        result
    }
    fn migrate_set(
        &self,
        table: &str,
        files: &[(&str, &str)],
        upgrade: bool,
    ) -> anyhow::Result<i64> {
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
        let mut applied = 0;
        if let Some(row) = current.first() {
            anyhow::ensure!(
                !row.get::<_, bool>(1)?,
                "Postgres migrations ({table}) are dirty"
            );
            applied = row.get(0)?;
        }
        let target = migration_target(table, files, applied, upgrade)?;
        for &(name, sql) in files {
            let version = migration_version(name)?;
            if version > applied && version <= target {
                db.command(sql)
                    .map_err(|e| anyhow::anyhow!("{table}/{name}: {e}"))?;
                db.command(&format!("DELETE FROM {table}"))?;
                db.command(&format!("INSERT INTO {table} VALUES ({version},false)"))?;
            }
        }
        Ok(applied)
    }
    /// The error of a statement, marked as worth a retry when it is the connection that failed.
    fn lost(&self, e: Error) -> Error {
        if self.conn.status() == libpq::connection::Status::Ok {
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
        if self.conn.transaction_status() != libpq::transaction::Status::Idle {
            let _ = self.command("ROLLBACK");
        }
    }
    pub fn command(&self, sql: &str) -> Result<()> {
        use crate::monitoring::sql;
        match sql {
            "BEGIN" => sql::begin("postgresql", "main"),
            "COMMIT" | "ROLLBACK" => sql::end_tx("postgresql", "main"),
            _ => {
                return sql::traced("postgresql", "main", sql, 0, || {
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
        crate::monitoring::sql::traced("postgresql", "main", &statement, 0, || {
            Self::check(
                self.conn
                    .exec_params(&statement, &[], &values, &[], Format::Text),
            )
            .map_err(|e| self.lost(e))
        })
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
        assert_eq!(super::migrate_lock("public", "traceway"), 3_115_116_942);
    }
}
