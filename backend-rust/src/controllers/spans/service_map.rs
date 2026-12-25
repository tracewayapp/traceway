//! Which services called which, and the databases, queues and hosts they called, drawn from spans.

use std::{
    collections::{BTreeMap, HashMap},
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::json;
use url::Url;

use super::{trace, unread};
use crate::{
    app::App,
    db::telemetry::{self, DURATION_BUCKETS, params_from_iter},
    error::Result,
    middleware::extract::Query,
    models::project::Project,
    monitoring,
    repositories::telemetry::{span_scope::Scope, spans::SETTINGS},
};

const PATIENCE: Duration = Duration::from_secs(20);

/// How many spans a map reads before it samples. SQLite reads them far slower than the others.
const BUDGET: i64 = if cfg!(any(feature = "duckdb", feature = "pgch")) {
    2_000_000
} else {
    500_000
};
/// Traces are sampled by the last three characters of their id, of which there are this many.
const SAMPLES: i64 = 16 * 16 * 16;
/// The busiest nodes are kept: a host per customer would fill the map with boxes nobody can read.
const MAX_NODES: usize = 150;
const MAX_ROWS: usize = 2000;

const FAILED: &str = "CASE WHEN status_code=2 THEN 1 ELSE 0 END";
/// A server or consumer span: a service was called from elsewhere.
pub(super) const ENTERS: &str = "span_kind IN (2,5)";

/// Where the spans of a map come from.
pub enum Source<'a> {
    Range(DateTime<Utc>, DateTime<Utc>),
    /// One trace, and the times to look for it between.
    Trace {
        id: &'a str,
        from: &'a str,
        to: &'a str,
    },
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ServiceMap {
    nodes: Vec<Node>,
    edges: Vec<Edge>,
    /// The share of the traces that was read, 1 for all of them.
    sampled_share: f64,
    truncated: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
enum Kind {
    Service,
    Database,
    Queue,
    Host,
}

/// A service that reported spans, or something a service called that did not.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct Node {
    id: String,
    kind: Kind,
    #[serde(skip_serializing_if = "Option::is_none")]
    project_id: Option<String>,
    name: String,
    /// The database or messaging system, such as postgresql or kafka.
    #[serde(skip_serializing_if = "String::is_empty")]
    system: String,
    calls: i64,
    errors: i64,
    /// The requests that started here, with nothing above them.
    roots: i64,
    p95_ms: f64,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct Edge {
    from: String,
    to: String,
    calls: i64,
    errors: i64,
    avg_ms: f64,
    /// One span of the connection, on the map of a single trace.
    #[serde(skip_serializing_if = "Option::is_none")]
    span_id: Option<String>,
}

/// The services one trace passed through and what they called.
pub fn of_trace(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<String>,
    query: Query,
) -> Result<Json<ServiceMap>> {
    let id = id.to_ascii_lowercase();
    let lookup = trace::requested(&project, &id, &query)?;
    let [_, _, from, to] = lookup.args();
    let projects: Vec<_> = trace::projects(&app, &project)?
        .into_iter()
        .map(|project| project.id)
        .collect();
    let until = Instant::now() + PATIENCE;
    let db = app.view(Some(until))?;
    let _drawing = monitoring::span("drawing trace service map");
    ServiceMap::read(&db, &projects, &Source::Trace { id: &id, from, to })
        .map(Json)
        .map_err(|error| {
            let message = "The service map of this trace took too long to read.";
            unread(error, until, message)
        })
}

impl ServiceMap {
    pub fn read(
        db: &telemetry::Connection,
        projects: &[String],
        source: &Source,
    ) -> telemetry::Result<Self> {
        Self::sample(db, projects, source, BUDGET)
    }

    /// Reads whole traces up to about `budget` spans, so that every connection inside of one is
    /// there, and scales the counts back up.
    fn sample(
        db: &telemetry::Connection,
        projects: &[String],
        source: &Source,
        budget: i64,
    ) -> telemetry::Result<Self> {
        let mut drawing = Drawing::default();
        if projects.is_empty() {
            return Ok(drawing.finish(1., false));
        }
        let (scope, share) = match *source {
            Source::Trace { id, from, to } => {
                drawing.names_spans = true;
                (Scope::traces(projects, from, to, [id]), 1.)
            }
            Source::Range(from, to) => {
                let mut scope = Scope::range(projects, from, to);
                let share = scope.sample(db, budget)?;
                (scope, share)
            }
        };
        drawing.services(db, &scope)?;
        let connections = drawing.connections(db, &scope)?;
        let targets = drawing.targets(db, &scope)?;
        Ok(drawing.finish(share, connections.max(targets) == MAX_ROWS))
    }
}

impl Scope {
    /// Narrows a range with more than `budget` spans to a share of its traces, and answers it.
    fn sample(&mut self, db: &telemetry::Connection, budget: i64) -> telemetry::Result<f64> {
        let total: i64 = db.query_row(
            &format!("SELECT count(*) FROM spans_v2 WHERE {}{SETTINGS}", self.sql),
            params_from_iter(&self.args),
            |row| row.get(0),
        )?;
        if total <= budget {
            return Ok(1.);
        }
        let kept = (SAMPLES * budget / total).max(1);
        self.sql += &format!(" AND substr(trace_id,30,3)<'{kept:03x}'");
        Ok(kept as f64 / SAMPLES as f64)
    }
}

/// Calls between two nodes, or of one.
#[derive(Default)]
struct Calls {
    calls: i64,
    errors: i64,
    nanos: f64,
    span: Option<String>,
}

impl Calls {
    fn read(row: &telemetry::Row, first: usize) -> telemetry::Result<Self> {
        Ok(Self {
            calls: row.get(first)?,
            errors: row.get(first + 1)?,
            nanos: row.get(first + 2)?,
            span: Some(row.get(first + 3)?),
        })
    }
}

/// A map in the making. A service is a project and a name: two projects may use the same one.
#[derive(Default)]
struct Drawing {
    nodes: BTreeMap<String, Node>,
    edges: BTreeMap<(String, String), Calls>,
    /// How many requests of a service were how long, by `telemetry::duration_bucket`.
    durations: HashMap<String, BTreeMap<i64, i64>>,
    /// The messages taken from each queue.
    consumed: HashMap<String, i64>,
    names_spans: bool,
}

impl Drawing {
    fn services(&mut self, db: &telemetry::Connection, scope: &Scope) -> telemetry::Result<()> {
        // A span an export was retried with counts twice: to pick one version of each would sort
        // the whole range.
        let sql = format!(
            "SELECT project_id,service_name,duration_bucket,count(*),CAST(sum(failed) AS BIGINT),CAST(sum(is_root) AS BIGINT)
            FROM (SELECT project_id,service_name,{} AS duration_bucket,{FAILED} AS failed,
                CASE WHEN parent_span_id='' THEN 1 ELSE 0 END AS is_root
                FROM spans_v2 WHERE {} AND ({ENTERS} OR parent_span_id='')) entries
            GROUP BY project_id,service_name,duration_bucket{SETTINGS}",
            telemetry::duration_bucket("duration"),
            scope.sql
        );
        let mut statement = db.prepare(&sql)?;
        let mut rows = statement.query(params_from_iter(&scope.args))?;
        while let Some(row) = rows.next()? {
            let calls: i64 = row.get(3)?;
            let node = self.service(row.get(0)?, row.get(1)?);
            node.calls += calls;
            node.errors += row.get::<_, i64>(4)?;
            node.roots += row.get::<_, i64>(5)?;
            let durations = node.id.clone();
            let durations = self.durations.entry(durations).or_default();
            *durations.entry(row.get(2)?).or_default() += calls;
        }
        Ok(())
    }

    /// Spans whose parent is of another service. Answers how many kinds of them there are.
    fn connections(
        &mut self,
        db: &telemetry::Connection,
        scope: &Scope,
    ) -> telemetry::Result<usize> {
        // One trace is small enough to look at every span, which also finds the services that
        // report being called as a plain span.
        let entry = if self.names_spans {
            String::new()
        } else {
            format!(" AND {ENTERS}")
        };
        let sql = format!(
            "SELECT parents.project,parents.service,children.project,children.service,
                count(*) AS calls,CAST(sum(children.failed) AS BIGINT),CAST(sum(children.nanos) AS DOUBLE PRECISION),min(children.id)
            FROM (SELECT project_id AS project,trace_id AS trace,span_id AS id,service_name AS service
                FROM spans_v2 WHERE {scope}) parents
            JOIN (SELECT project_id AS project,trace_id AS trace,parent_span_id AS parent,span_id AS id,
                service_name AS service,{FAILED} AS failed,duration AS nanos
                FROM spans_v2 WHERE {scope}{entry} AND parent_span_id<>'') children
            ON parents.trace=children.trace AND parents.id=children.parent
            WHERE parents.project<>children.project OR parents.service<>children.service
            GROUP BY parents.project,parents.service,children.project,children.service
            ORDER BY calls DESC LIMIT {MAX_ROWS}{SETTINGS}",
            scope = scope.sql
        );
        let args = scope.args.iter().chain(&scope.args);
        let mut statement = db.prepare(&sql)?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut read = 0;
        while let Some(row) = rows.next()? {
            read += 1;
            let from = self.service(row.get(0)?, row.get(1)?).id.clone();
            let to = self.service(row.get(2)?, row.get(3)?).id.clone();
            self.connect(from, to, Calls::read(row, 4)?);
        }
        Ok(read)
    }

    /// Calls nobody answered with a span, by what their attributes say was called. Answers how many
    /// kinds of them there are.
    fn targets(&mut self, db: &telemetry::Connection, scope: &Scope) -> telemetry::Result<usize> {
        let mut args = Vec::new();
        let mut attribute = |keys: &[&str]| {
            let values = keys.iter().map(|key| {
                args.push(format!("$.{}", json!(key)));
                format!("nullif({},'')", telemetry::json_value("span_attributes"))
            });
            let values: Vec<_> = values.collect();
            format!("coalesce({},'')", values.join(","))
        };
        let columns = [
            ("called_database", &["db.system.name", "db.system"][..]),
            ("namespace", &["db.namespace", "db.name"]),
            ("messaging", &["messaging.system"]),
            (
                "destination",
                &["messaging.destination.name", "messaging.destination"],
            ),
            ("address", &["server.address", "net.peer.name", "http.host"]),
            ("peer", &["peer.service"]),
            ("full_url", &["url.full", "http.url"]),
        ]
        .map(|(name, keys)| format!("{} AS {name}", attribute(keys)))
        .join(",");
        // The whole URL would make a group of every request.
        let origin = "CASE WHEN address<>'' OR called_database<>'' OR messaging<>'' THEN ''
            WHEN instr(substr(full_url,9),'/')=0 THEN full_url
            ELSE substr(full_url,1,instr(substr(full_url,9),'/')+7) END";
        let groups = "project,service,consumes,called_database,namespace,messaging,destination,address,peer,origin";
        // The two ids are compared as one text: SQLite would read the whole list again for each row.
        let sql = format!(
            "SELECT {groups},count(*) AS calls,CAST(sum(failed) AS BIGINT),CAST(sum(nanos) AS DOUBLE PRECISION),min(id)
            FROM (SELECT sent.*,{origin} AS origin FROM (
                SELECT project_id AS project,service_name AS service,span_id AS id,
                    CASE WHEN span_kind=5 THEN 1 ELSE 0 END AS consumes,{FAILED} AS failed,duration AS nanos,{columns}
                FROM spans_v2 WHERE {scope} AND (span_kind IN (3,4) OR (span_kind=5 AND parent_span_id=''))
                AND trace_id||span_id NOT IN (SELECT trace_id||parent_span_id FROM spans_v2
                    WHERE {scope} AND {ENTERS} AND parent_span_id<>'')) sent) unanswered
            GROUP BY {groups} ORDER BY calls DESC LIMIT {MAX_ROWS}{SETTINGS}",
            scope = scope.sql
        );
        let args = args.iter().chain(&scope.args).chain(&scope.args);
        let mut statement = db.prepare(&sql)?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut read = 0;
        while let Some(row) = rows.next()? {
            read += 1;
            let called = Called {
                database: row.get(3)?,
                namespace: row.get(4)?,
                messaging: row.get(5)?,
                destination: row.get(6)?,
                address: row.get(7)?,
                peer: row.get(8)?,
                url: row.get(9)?,
            };
            let Some((kind, system, name)) = called.target() else {
                continue;
            };
            let service = self.service(row.get(0)?, row.get(1)?).id.clone();
            let calls = Calls::read(row, 10)?;
            let target = self.dependency(kind, system, name);
            let id = target.id.clone();
            if row.get::<_, i64>(2)? == 1 {
                *self.consumed.entry(id.clone()).or_default() += calls.calls;
                self.connect(id, service, calls);
            } else {
                target.calls += calls.calls;
                target.errors += calls.errors;
                self.connect(service, id, calls);
            }
        }
        Ok(read)
    }

    fn service(&mut self, project: String, name: String) -> &mut Node {
        let id = format!("{project}|{name}");
        self.node(id, Kind::Service, Some(project), String::new(), name)
    }

    fn dependency(&mut self, kind: Kind, system: String, name: String) -> &mut Node {
        let word = match kind {
            Kind::Service => "service",
            Kind::Database => "database",
            Kind::Queue => "queue",
            Kind::Host => "host",
        };
        self.node(format!("{word}|{system}|{name}"), kind, None, system, name)
    }

    fn node(
        &mut self,
        id: String,
        kind: Kind,
        project_id: Option<String>,
        system: String,
        name: String,
    ) -> &mut Node {
        self.nodes.entry(id.clone()).or_insert(Node {
            id,
            kind,
            project_id,
            name,
            system,
            calls: 0,
            errors: 0,
            roots: 0,
            p95_ms: 0.,
        })
    }

    fn connect(&mut self, from: String, to: String, more: Calls) {
        let edge = self.edges.entry((from, to)).or_default();
        edge.calls += more.calls;
        edge.errors += more.errors;
        edge.nanos += more.nanos;
        edge.span = [edge.span.take(), more.span].into_iter().flatten().min();
    }

    /// The map of all traces, of which `share` was read.
    fn finish(self, share: f64, mut truncated: bool) -> ServiceMap {
        let scaled = |count: i64| (count as f64 / share).round() as i64;
        let mut nodes: Vec<_> = self.nodes.into_values().collect();
        for node in &mut nodes {
            // A queue whose producers are not traced is as busy as its consumers.
            let consumed = self.consumed.get(&node.id).copied().unwrap_or_default();
            node.calls = scaled(node.calls.max(consumed));
            node.errors = scaled(node.errors);
            node.roots = scaled(node.roots);
            node.p95_ms = self.durations.get(&node.id).map_or(0., p95);
        }
        // Both are in the order of their ids, which a stable sort keeps among the equally busy.
        nodes.sort_by_key(|node| -node.calls);
        truncated |= nodes.len() > MAX_NODES;
        nodes.truncate(MAX_NODES);
        let kept = |id: &str| nodes.iter().any(|node| node.id == id);
        let mut edges: Vec<_> = self
            .edges
            .into_iter()
            .filter(|((from, to), _)| kept(from) && kept(to))
            .map(|((from, to), edge)| Edge {
                from,
                to,
                calls: scaled(edge.calls),
                errors: scaled(edge.errors),
                avg_ms: edge.nanos / edge.calls.max(1) as f64 / 1e6,
                span_id: edge.span.filter(|_| self.names_spans),
            })
            .collect();
        edges.sort_by_key(|edge| -edge.calls);
        ServiceMap {
            nodes,
            edges,
            sampled_share: share,
            truncated,
        }
    }
}

/// The 95th percentile in milliseconds, within what a bucket spans.
fn p95(durations: &BTreeMap<i64, i64>) -> f64 {
    let total: i64 = durations.values().sum();
    let rank = (total as f64 * 0.95).ceil() as i64;
    let mut seen = 0;
    let bucket = durations.iter().find(|(_, count)| {
        seen += **count;
        seen >= rank
    });
    bucket.map_or(0., |(&bucket, _)| {
        ((bucket as f64 + 0.5) / f64::from(DURATION_BUCKETS)).exp2() / 1e6
    })
}

/// What a span says about the other side of its call.
#[derive(Default)]
struct Called {
    database: String,
    namespace: String,
    messaging: String,
    destination: String,
    address: String,
    peer: String,
    url: String,
}

impl Called {
    /// The kind, system and name of what was called, unless nothing says.
    fn target(self) -> Option<(Kind, String, String)> {
        fn first<const N: usize>(names: [&str; N]) -> Option<String> {
            let name = names.into_iter().find(|name| !name.is_empty());
            name.map(str::to_owned)
        }
        if !self.messaging.is_empty() {
            let name = first([&self.destination, &self.address, &self.messaging])?;
            return Some((Kind::Queue, self.messaging, name));
        }
        if !self.database.is_empty() {
            // Every service has a localhost of its own.
            let local = matches!(self.address.as_str(), "localhost" | "127.0.0.1" | "::1");
            let name = if local {
                first([&self.namespace, &self.address])
            } else {
                first([&self.address, &self.namespace, &self.database])
            };
            return Some((Kind::Database, self.database, name?));
        }
        let url = Url::parse(&self.url).ok();
        let host = url.as_ref().and_then(Url::host_str).unwrap_or_default();
        let host = host.trim_matches(['[', ']']);
        let name = first([&self.peer, &self.address, host])?;
        Some((Kind::Host, String::new(), name))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_call_goes_to_what_its_attributes_name() {
        let target = |called: Called| {
            let (kind, system, name) = called.target()?;
            Some((kind, format!("{system} {name}")))
        };
        let some = |kind, name: &str| Some((kind, name.to_owned()));
        let database = |address: &str, namespace: &str| Called {
            database: "postgresql".into(),
            address: address.into(),
            namespace: namespace.into(),
            ..Called::default()
        };
        let named = |name| some(Kind::Database, name);
        assert_eq!(target(database("pg", "orders")), named("postgresql pg"));
        assert_eq!(
            target(database("::1", "orders")),
            named("postgresql orders")
        );
        assert_eq!(target(database("::1", "")), named("postgresql ::1"));
        assert_eq!(target(database("", "")), named("postgresql postgresql"));
        let queue = Called {
            messaging: "kafka".into(),
            address: "broker".into(),
            ..Called::default()
        };
        assert_eq!(target(queue), some(Kind::Queue, "kafka broker"));
        let url = |url: &str| Called {
            url: url.into(),
            ..Called::default()
        };
        let host = |name| some(Kind::Host, name);
        assert_eq!(target(url("https://cards.test:8443")), host(" cards.test"));
        assert_eq!(target(url("http://[::1]:80")), host(" ::1"));
        assert_eq!(target(url("/relative")), None);
    }

    #[test]
    fn a_percentile_is_close_to_the_exact_one() {
        let bucket = |millis: f64| ((millis * 1e6).log2() * 16.).floor() as i64;
        let durations = BTreeMap::from([(bucket(10.), 95), (bucket(400.), 5)]);
        assert!((p95(&durations) - 10.).abs() < 0.3);
        let durations = BTreeMap::from([(bucket(10.), 94), (bucket(400.), 6)]);
        assert!((p95(&durations) - 400.).abs() < 12.);
    }
}
