//! Counts the good and the total events of an indicator, slice by slice.

use super::{spans, store::slo_counts::SESSIONS};
use crate::{
    db::telemetry::{self, Connection, params_from_iter},
    error::{Result, internal},
    models::{
        sli::{Monitor, Sli},
        slo::{Count, Slices, instant},
    },
    time::stamp,
};

/// The slices of `step` seconds that start in `from..to`.
#[derive(Clone, Copy)]
pub struct Window<'a> {
    pub project: &'a str,
    pub step: i64,
    pub from: i64,
    pub to: i64,
}

/// The slices of an indicator that events are counted for. A metric has none.
pub fn count(db: &Connection, window: Window, sli: &Sli) -> Result<Slices> {
    let Some(events) = events(window, sli) else {
        return Err(internal("an indicator without a source"));
    };
    let mut statement = db.prepare(&events.sql(window.step))?;
    // What is good is selected, and so bound, before the scope.
    let args = events.good_args.iter().chain(&events.args);
    let mut rows = statement.query(params_from_iter(args))?;
    let mut slices = Slices::new();
    while let Some(row) = rows.next()? {
        let at = row.get(0)?;
        if (window.from..window.to).contains(&at) {
            let count = Count {
                good: row.get(1)?,
                total: row.get(2)?,
            };
            slices.insert(at, count);
        }
    }
    Ok(slices)
}

fn events(window: Window, sli: &Sli) -> Option<Events> {
    Some(match sli {
        Sli::Metric(_) => return None,
        Sli::Endpoint(sli) => {
            let mut events = Events::new(window, "endpoints_v2", "recorded_at", "status_code<500");
            events.counting = Counting::Distinct;
            events.only("endpoint", &sli.endpoint);
            if let Some(slowest) = sli.good.slowest() {
                events.and("is_stream=0");
                events.good = format!("duration<={slowest}");
            }
            events
        }
        Sli::Task(sli) => {
            let mut events = Events::new(window, "tasks_v2", "recorded_at", "");
            events.counting = Counting::Distinct;
            events.only("task_name", &sli.task_name);
            let failed = "trace_id,span_id FROM exceptions_v2 WHERE trace_type='task'";
            events.unless_failed(window, "(trace_id,span_id)", failed, 6);
            events
        }
        Sli::Session(sli) => {
            let mut events = Events::new(window, SESSIONS, "started_at", "");
            events.only("app_version", &sli.app_version);
            let mut failed =
                "session_id FROM exceptions_v2 WHERE session_id IS NOT NULL".to_owned();
            if !sli.include_messages {
                failed.push_str(" AND is_message=0");
            }
            events.unless_failed(window, "id", &failed, 2);
            events
        }
        Sli::Monitor(Monitor { check_ids }) => {
            let mut events = Events::new(window, "check_results", "recorded_at", "status='up'");
            events.counting = Counting::Performed;
            let ids: Vec<_> = check_ids.iter().map(i64::to_string).collect();
            events.and(&format!("check_id IN ({})", ids.join(",")));
            events
        }
        Sli::Span(sli) => {
            let mut events = Events::new(window, "spans_v2", "recorded_at", "status_code!=2");
            events.only("name", &sli.name);
            events.only("service_name", &sli.service_name);
            if let Some(kind) = sli.kind {
                events.and(&format!("span_kind={kind}"));
            }
            for attribute in &sli.attributes {
                events.and(&format!("{}=?", telemetry::json_value("span_attributes")));
                events
                    .args
                    .push(format!("$.{}", serde_json::json!(attribute.key)));
                events.args.push(attribute.value.clone());
            }
            if let Some(slowest) = sli.good.slowest() {
                events.good = format!("duration<={slowest}");
            }
            events
        }
    })
}

/// Rows of one telemetry table, and what makes one of them good.
struct Events {
    table: &'static str,
    time: &'static str,
    scope: String,
    args: Vec<String>,
    good: String,
    good_args: Vec<String>,
    counting: Counting,
}

enum Counting {
    Rows,
    /// A row can be stored more than once.
    Distinct,
    /// A run that never happened is neither good nor bad.
    Performed,
}

impl Events {
    fn new(window: Window, table: &'static str, time: &'static str, good: &str) -> Self {
        Self {
            table,
            time,
            scope: format!("project_id=? AND {time} BETWEEN ? AND ?"),
            args: vec![
                window.project.to_owned(),
                stamp(instant(window.from)),
                stamp(instant(window.to)),
            ],
            good: good.to_owned(),
            good_args: vec![],
            counting: Counting::Rows,
        }
    }

    fn and(&mut self, condition: &str) {
        self.scope.push_str(" AND ");
        self.scope.push_str(condition);
    }

    /// Keeps the rows whose `column` is `value`, unless that is empty.
    fn only(&mut self, column: &str, value: &str) {
        if !value.is_empty() {
            self.and(&format!("{column}=?"));
            self.args.push(value.to_owned());
        }
    }

    /// Makes a row good unless one of these exceptions names it by `key`, up to `hours` after the
    /// last slice.
    fn unless_failed(&mut self, window: Window, key: &str, exceptions: &str, hours: i64) {
        self.good = format!(
            "{key} NOT IN (SELECT {exceptions} AND project_id=? AND recorded_at BETWEEN ? AND ?)"
        );
        self.good_args = vec![
            window.project.to_owned(),
            stamp(instant(window.from)),
            stamp(instant(window.to + hours * 3600)),
        ];
    }

    fn sql(&self, step: i64) -> String {
        let good = &self.good;
        let counts = match self.counting {
            Counting::Distinct => {
                format!("COUNT(DISTINCT CASE WHEN {good} THEN id END),COUNT(DISTINCT id)")
            }
            Counting::Performed => format!(
                "CAST(SUM(CASE WHEN {good} THEN 1 ELSE 0 END) AS BIGINT),\
                CAST(SUM(CASE WHEN status!='missed' THEN 1 ELSE 0 END) AS BIGINT)"
            ),
            Counting::Rows => {
                format!("CAST(SUM(CASE WHEN {good} THEN 1 ELSE 0 END) AS BIGINT),COUNT(*)")
            }
        };
        let source = if self.table == "spans_v2" {
            spans::winning(&self.scope)
        } else {
            format!("{} WHERE {}", self.table, self.scope)
        };
        let slot = telemetry::bucket_of(self.time, step);
        format!("SELECT {slot} AS slot,{counts} FROM {source} GROUP BY slot")
    }
}
