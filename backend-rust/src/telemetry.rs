use std::{borrow::Cow, cell::RefCell};

use chrono::{DateTime, Utc};

#[cfg(feature = "duckdb")]
pub use super::monitoring::duck::Connection;
#[cfg(feature = "pgch")]
pub use super::remote::{Connection, Row, params_from_iter};
#[cfg(feature = "duckdb")]
pub use duckdb::{Error, Result, Row, ToSql, params, params_from_iter};
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub use rusqlite::{Connection, Error, Result, Row, ToSql, params, params_from_iter};
#[cfg(feature = "pgch")]
pub use rusqlite::{Error, Result, ToSql, params};

#[cfg(not(feature = "pgch"))]
#[cfg_attr(any(not(test), feature = "duckdb"), allow(dead_code))]
pub fn open(path: &str) -> anyhow::Result<Connection> {
    let mut db = open_store(path)?;
    migrate(&mut db)?;
    Ok(db)
}
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub fn open_store(path: &str) -> anyhow::Result<Connection> {
    crate::database::connect(&file(path), true)
}
/// Opens further connections of the database for reads.
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub fn reader(
    _: &Connection,
    path: &str,
) -> anyhow::Result<impl Fn() -> anyhow::Result<Connection> + Send + Sync + 'static> {
    let file = file(path);
    Ok(move || {
        super::monitoring::sql::before_open();
        let db = Connection::open(&file)?;
        crate::database::telemetry_settings(&db)?;
        // What must not wait for a writer must not be one.
        db.execute_batch("PRAGMA query_only=ON")?;
        super::monitoring::sql::hook(&db, true);
        Ok(db)
    })
}
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
fn file(path: &str) -> String {
    format!("{}_telemetry.db", path.strip_suffix(".db").unwrap_or(path))
}
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub fn migrate(db: &mut Connection) -> anyhow::Result<()> {
    crate::database::migrate(db, "sqlite_telemetry", super::SQLITE_TELEMETRY)
}

#[cfg(feature = "duckdb")]
impl From<duckdb::Error> for super::Error {
    fn from(e: duckdb::Error) -> Self {
        super::monitoring::duck::failed(&e);
        super::Error::storage(e, &["out of memory", "could not set lock on file"])
    }
}

#[cfg(feature = "duckdb")]
pub fn open_store(path: &str) -> anyhow::Result<Connection> {
    // Match the Go driver's file format even when linked against DuckDB 2.x.
    let config = duckdb::Config::default().with("storage_compatibility_version", "v1.5.0")?;
    let file = format!(
        "{}_telemetry.duckdb",
        path.strip_suffix(".db").unwrap_or(path)
    );
    let db = Connection::from(duckdb::Connection::open_with_flags(&file, config)?);
    db.execute_batch("SET preserve_insertion_order=false;CREATE TABLE IF NOT EXISTS schema_migrations(version VARCHAR PRIMARY KEY, applied_at TIMESTAMP DEFAULT now())")?;
    for setting in ["threads", "memory_limit", "checkpoint_threshold"] {
        if let Ok(value) = std::env::var(format!("DUCKDB_{}", setting.to_ascii_uppercase()))
            && !value.is_empty()
        {
            db.execute_batch(&format!("SET {setting}='{}'", value.replace('\'', "''")))?;
        }
    }
    super::monitoring::log(&format!("DuckDB telemetry database opened at {file}"));
    Ok(db)
}
/// Opens further connections of the database for reads.
#[cfg(feature = "duckdb")]
pub fn reader(
    db: &Connection,
    _: &str,
) -> anyhow::Result<impl Fn() -> anyhow::Result<Connection> + Send + Sync + 'static> {
    let db = std::sync::Mutex::new(db.try_clone()?);
    Ok(move || Ok(super::unwind::connection(&db).try_clone()?))
}
#[cfg(feature = "duckdb")]
pub fn migrate(db: &mut Connection) -> anyhow::Result<()> {
    for (name, sql) in super::DUCKDB_TELEMETRY {
        if db.query_row(
            "SELECT count(*) FROM schema_migrations WHERE version=?",
            [name],
            |r| r.get::<_, usize>(0),
        )? != 0
        {
            continue;
        }
        super::monitoring::log(&format!("migrations: applying duckdb_telemetry/{name}"));
        let started = std::time::Instant::now();
        let tx = db.transaction()?;
        tx.execute_batch(sql)
            .map_err(|e| anyhow::anyhow!("{name}: {e}"))?;
        tx.execute("INSERT INTO schema_migrations(version) VALUES (?)", [name])?;
        tx.commit()?;
        super::monitoring::log(&format!(
            "migrations: applied duckdb_telemetry/{name} in {}",
            super::monitoring::go_millis(started.elapsed())
        ));
    }
    Ok(())
}

/// Every row of a query, each read by `read`.
pub fn collect<T, A: IntoIterator>(
    db: &Connection,
    sql: &str,
    args: A,
    mut read: impl FnMut(&Row) -> crate::Result<T>,
) -> crate::Result<Vec<T>>
where
    A::Item: ToSql,
{
    let mut statement = db.prepare(sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut found = Vec::new();
    while let Some(row) = rows.next()? {
        found.push(read(row)?);
    }
    Ok(found)
}

/// A stored time, which each store spells in its own way.
pub fn time(stored: String) -> crate::Result<DateTime<Utc>> {
    let shown = crate::display_date(stored);
    shown
        .parse()
        .map_err(|_| crate::internal(format!("{shown} is not a time")))
}

pub fn like_pattern(text: &str) -> String {
    let text = text
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    format!("%{text}%")
}

/// The text at the JSON path it binds. ClickHouse has maps and no such functions: its client writes
/// the lookup out (`remote::clickhouse::bind`).
pub fn json_string(column: &str) -> String {
    if cfg!(feature = "pgch") {
        return format!("mapValueOrNull({column},?)");
    }
    let function = if cfg!(feature = "duckdb") {
        "json_extract_string"
    } else {
        "json_extract"
    };
    format!("{function}({column},?)")
}
/// `json_string` to compare with a value: a missing key reads '' on ClickHouse, whose bloom filters
/// only know this form.
pub fn json_value(column: &str) -> String {
    if cfg!(feature = "pgch") {
        return format!("mapValue({column},?)");
    }
    json_string(column)
}
pub fn json_has(column: &str) -> String {
    if cfg!(feature = "pgch") {
        return format!("mapHas({column},?)");
    }
    format!("({} IS NOT NULL)", json_string(column))
}
pub fn epoch(column: &str) -> String {
    if cfg!(feature = "pgch") {
        return format!("toInt64(toUnixTimestamp({column}))");
    }
    if cfg!(feature = "duckdb") {
        format!("CAST(floor(epoch({column})) AS BIGINT)")
    } else {
        format!("unixepoch({column})")
    }
}

pub fn bucket(step: i64) -> String {
    bucket_of("recorded_at", step)
}
pub fn bucket_of(column: &str, step: i64) -> String {
    let seconds = epoch(column);
    if cfg!(any(feature = "duckdb", feature = "pgch")) {
        format!("CAST(floor({seconds}/{step}) AS BIGINT)*{step}")
    } else {
        // Bundled SQLite lacks floor(). Also align times before the Unix epoch.
        format!("({seconds}-(({seconds}%{step}+{step})%{step}))")
    }
}

/// The quantiles of `v` in each group `k` of `values`, which selects both; NULLs are left out.
/// SQLite has no function for them: it reads the values at the two positions around each one.
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub fn quantiles<K: rusqlite::types::FromSql + Ord>(
    db: &Connection,
    values: &str,
    args: &[String],
    qs: &[f64],
) -> Result<std::collections::BTreeMap<K, Vec<f64>>> {
    let at: Vec<_> = qs
        .iter()
        .map(|q| format!("CAST((n-1)*{q} AS INTEGER),CAST((n-1)*{q} AS INTEGER)+1"))
        .collect();
    let mut stmt = db.prepare(&format!(
        "SELECT k,n,i,v FROM (SELECT k,v,row_number() OVER (PARTITION BY k ORDER BY v)-1 AS i,count(*) OVER (PARTITION BY k) AS n FROM ({values}) WHERE v IS NOT NULL) WHERE i IN ({})",
        at.join(",")
    ))?;
    let mut rows = stmt.query(params_from_iter(args))?;
    let mut groups = std::collections::BTreeMap::<K, (i64, Vec<(i64, f64)>)>::new();
    while let Some(row) = rows.next()? {
        let group = groups.entry(row.get(0)?).or_default();
        group.0 = row.get(1)?;
        group.1.push((row.get(2)?, row.get(3)?));
    }
    let quantile = |(n, at): &(i64, Vec<(i64, f64)>), q: f64| {
        let position = (n - 1) as f64 * q;
        let value = |i: i64| at.iter().find(|v| v.0 == i).map(|v| v.1);
        let low = value(position as i64).unwrap_or_default();
        match value(position as i64 + 1) {
            Some(high) if position.fract() > 0. => low + position.fract() * (high - low),
            _ => low,
        }
    };
    Ok(groups
        .into_iter()
        .map(|(k, group)| (k, qs.iter().map(|q| quantile(&group, *q)).collect()))
        .collect())
}

#[cfg(feature = "duckdb")]
type Writer<'a> = super::monitoring::duck::Appender<'a>;
#[cfg(feature = "pgch")]
type Writer<'a> = super::remote::Statement<'a>;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
type Writer<'a> = rusqlite::CachedStatement<'a>;

/// Inserts many rows into one table. DuckDB appends them: a statement a row takes it a hundred times
/// as long.
pub struct Inserter<'a> {
    db: &'a Connection,
    table: &'static str,
    columns: Cow<'static, str>,
    writer: Option<Writer<'a>>,
}
impl<'a> Inserter<'a> {
    pub fn new(
        db: &'a Connection,
        table: &'static str,
        columns: impl Into<Cow<'static, str>>,
    ) -> Self {
        Self {
            db,
            table,
            columns: columns.into(),
            writer: None,
        }
    }
    fn open(&self) -> Result<Writer<'a>> {
        let columns = self.columns.split(',').collect::<Vec<_>>();
        #[cfg(feature = "duckdb")]
        return self.db.appender_with_columns(self.table, &columns);
        #[cfg(not(feature = "duckdb"))]
        self.db.prepare_cached(&format!(
            "INSERT INTO {}({}) VALUES({})",
            self.table,
            self.columns,
            vec!["?"; columns.len()].join(",")
        ))
    }
    pub fn add(&mut self, row: &[&dyn ToSql]) -> Result<()> {
        if self.writer.is_none() {
            self.writer = Some(self.open()?);
        }
        let writer = self.writer.as_mut().expect("it was just opened");
        #[cfg(feature = "duckdb")]
        return writer.append_row(row);
        #[cfg(not(feature = "duckdb"))]
        writer.execute(row).map(drop)
    }
    /// Before the transaction commits: what is dropped instead may fail unseen.
    pub fn finish(self) -> Result<()> {
        #[cfg(feature = "duckdb")]
        if let Some(mut writer) = self.writer {
            writer.flush()?;
        }
        Ok(())
    }
}

/// The rows one transaction inserts, by table.
pub struct Inserts<'a> {
    pub db: &'a Connection,
    tables: RefCell<Vec<Inserter<'a>>>,
}
impl<'a> Inserts<'a> {
    pub fn new(db: &'a Connection) -> Self {
        Self {
            db,
            tables: RefCell::default(),
        }
    }
    pub fn add(&self, table: &'static str, columns: &str, row: &[&dyn ToSql]) -> Result<()> {
        let mut tables = self.tables.borrow_mut();
        let known = tables
            .iter()
            .position(|t| t.table == table && t.columns == columns);
        let at = known.unwrap_or(tables.len());
        if known.is_none() {
            tables.push(Inserter::new(self.db, table, columns.to_owned()));
        }
        tables[at].add(row)
    }
    /// A span: `columns` and `row` hold what follows its project and trace.
    pub fn span(
        &self,
        project: &str,
        trace: &str,
        columns: &str,
        row: &[&dyn ToSql],
    ) -> Result<()> {
        let mut all: Vec<&dyn ToSql> = vec![&project, &trace];
        all.extend_from_slice(row);
        if cfg!(feature = "duckdb") {
            let key = format!("{project}:{trace}");
            all.push(&key);
            let columns = format!("project_id,trace_id,{columns},trace_key");
            return self.add("spans_v2", &columns, &all);
        }
        self.add("spans_v2", &format!("project_id,trace_id,{columns}"), &all)
    }
    /// Before the transaction commits, as an inserter's.
    pub fn finish(self) -> Result<()> {
        self.tables
            .into_inner()
            .into_iter()
            .try_for_each(Inserter::finish)
    }
}
