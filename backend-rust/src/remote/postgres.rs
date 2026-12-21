use super::*;
use libpq::{Format, Status};
use std::ffi::CString;

pub struct Store {
    conn: libpq::Connection,
    pub last: Cell<i64>,
}
impl Store {
    pub fn open() -> anyhow::Result<Self> {
        let opts = [
            ("host", setting("POSTGRES_HOST", "localhost")),
            ("port", setting("POSTGRES_PORT", "5432")),
            ("user", setting("POSTGRES_USERNAME", "traceway")),
            ("password", setting("POSTGRES_PASSWORD", "")),
            ("dbname", setting("POSTGRES_DATABASE", "traceway")),
            ("sslmode", setting("POSTGRES_SSLMODE", "disable")),
        ];
        let conn = libpq::Connection::with_params(
            &opts.iter().map(|(k, v)| (*k, v.as_str())).collect(),
            false,
        )
        .map_err(failure)?;
        let db = Self {
            conn,
            last: Cell::new(0),
        };
        db.command("SET TIME ZONE 'UTC'")?;
        db.command("BEGIN")?;
        db.command("SELECT pg_advisory_xact_lock(824737010)")?;
        db.command("CREATE TABLE IF NOT EXISTS schema_migrations(version bigint PRIMARY KEY,dirty boolean NOT NULL)")?;
        let current = db.query("SELECT version,dirty FROM schema_migrations", vec![])?;
        let mut applied = 0;
        if let Some(row) = current.first() {
            anyhow::ensure!(!row.get::<_, bool>(1)?, "Postgres migrations are dirty");
            applied = row.get(0)?;
        }
        for &(name, sql) in crate::PG {
            let version = name[..4].parse::<i64>()?;
            if version > applied {
                db.command(sql)
                    .map_err(|e| anyhow::anyhow!("{name}: {e}"))?;
                db.command("DELETE FROM schema_migrations")?;
                db.command(&format!(
                    "INSERT INTO schema_migrations VALUES ({version},false)"
                ))?;
            }
        }
        db.command("COMMIT")?;
        Ok(db)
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
                    Self::check(self.conn.exec(sql)).map(|_| ())
                });
            }
        }
        Self::check(self.conn.exec(sql)).map(|_| ())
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
            self.run(sql, args)?.cmd_tuples().map_err(failure)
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
