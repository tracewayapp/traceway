//! One pass over the history: whole days, the newest first, and the tables of a day in the order they
//! depend on each other. What is done is noted by day and table, so a pass can stop and go on later.

use std::{
    collections::HashMap,
    iter,
    sync::{
        Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::Instant,
};

use anyhow::{Context, ensure};
use chrono::{DateTime, NaiveDate, SecondsFormat, Utc};
use rusqlite::params;

use super::{
    day::Mover,
    legacy::{Table, as_text, parse_time},
    log,
};
use crate::{app::App, unwind::Lock};

pub struct Limits {
    pub oldest: Option<NaiveDate>,
    pub workers: usize,
    /// How many rows are read and written at once.
    pub page: usize,
}

/// How far a day of a table has come.
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum State {
    /// Some of its rows may have been moved.
    Started,
    Done,
}

impl State {
    fn name(self) -> &'static str {
        match self {
            Self::Started => "started",
            Self::Done => "done",
        }
    }
}

/// The first and the last day a table has rows of.
type Range = (NaiveDate, NaiveDate);

/// Moves everything that was not moved yet. After a failure the other workers finish what they are at,
/// and the first failure is returned.
pub fn run(app: &App, limits: &Limits) -> anyhow::Result<()> {
    let pass = Pass {
        app,
        states: states(app)?,
        ranges: ranges(app)?,
        page: limits.page,
        stop: AtomicBool::new(false),
    };
    let first = pass.ranges.values().map(|(first, _)| *first).min();
    let last = pass.ranges.values().map(|(_, last)| *last).max();
    let (Some(first), Some(last)) = (first, last) else {
        log("the old tables are empty, nothing to move");
        return Ok(());
    };
    let first = limits.oldest.map_or(first, |oldest| oldest.max(first));
    log(&format!(
        "starting pass from {last} back to {first} with {} workers",
        limits.workers
    ));
    let started = Instant::now();
    pass.move_days(days_back(last, first), limits.workers)?;
    log(&format!(
        "done, every day from {last} back to {first} is in the V2 tables ({:?})",
        started.elapsed()
    ));
    Ok(())
}

fn days_back(last: NaiveDate, first: NaiveDate) -> impl Iterator<Item = NaiveDate> + Send {
    iter::successors(Some(last), NaiveDate::pred_opt).take_while(move |day| *day >= first)
}

struct Pass<'a> {
    app: &'a App,
    /// The days that an earlier pass has started, by the name of their table.
    states: HashMap<(String, NaiveDate), State>,
    ranges: HashMap<Table, Range>,
    page: usize,
    stop: AtomicBool,
}

impl Pass<'_> {
    fn move_days(
        &self,
        days: impl Iterator<Item = NaiveDate> + Send,
        workers: usize,
    ) -> anyhow::Result<()> {
        let days = Mutex::new(days);
        let work = || {
            while !self.stop.load(Ordering::Relaxed) {
                let Some(day) = days.guard().next() else {
                    break;
                };
                self.move_day(day)
                    .inspect_err(|_| self.stop.store(true, Ordering::Relaxed))?;
            }
            Ok(())
        };
        let failure = Mutex::new(None);
        thread::scope(|scope| {
            for _ in 0..workers {
                scope.spawn(|| {
                    if let Err(e) = work() {
                        failure.guard().get_or_insert(e);
                    }
                });
            }
        });
        let failure = failure.guard().take();
        failure.map_or(Ok(()), Err)
    }

    fn move_day(&self, day: NaiveDate) -> anyhow::Result<()> {
        for table in Table::ALL {
            let has_rows = self
                .ranges
                .get(&table)
                .is_some_and(|(first, last)| (*first..=*last).contains(&day));
            let state = self.states.get(&(table.name().into(), day));
            if has_rows && state != Some(&State::Done) {
                ensure!(!self.stop.load(Ordering::Relaxed), "move-over cancelled");
                let is_resumed = state == Some(&State::Started);
                self.move_table(table, day, is_resumed)
                    .with_context(|| format!("move-over of {} {day}", table.name()))?;
            }
        }
        Ok(())
    }

    fn move_table(&self, table: Table, day: NaiveDate, is_resumed: bool) -> anyhow::Result<()> {
        save(self.app, table, day, State::Started, 0)?;
        log(&format!(
            "{day} {}: starting (resumed={is_resumed})",
            table.name()
        ));
        let started = Instant::now();
        let mover = Mover {
            app: self.app,
            table,
            day,
            is_resumed,
            page: self.page,
            stop: &self.stop,
        };
        let rows = mover.run()?;
        save(self.app, table, day, State::Done, rows)?;
        log(&format!(
            "{day} {}: {rows} rows in {:?}",
            table.name(),
            started.elapsed()
        ));
        Ok(())
    }
}

/// Notes how far a day has come.
pub fn save(
    app: &App,
    table: Table,
    day: NaiveDate,
    state: State,
    rows: usize,
) -> anyhow::Result<()> {
    app.db()?
        .execute(
            "INSERT INTO v2_move_over_days (source_table, day, state, moved_rows, updated_at) VALUES (?, ?, ?, ?, ?)
             ON CONFLICT (source_table, day) DO UPDATE SET state = excluded.state, moved_rows = excluded.moved_rows, updated_at = excluded.updated_at",
            params![
                table.name(),
                day.to_string(),
                state.name(),
                rows as i64,
                Utc::now().to_rfc3339_opts(SecondsFormat::AutoSi, true)
            ],
        )
        .context("saving the progress")?;
    Ok(())
}

fn states(app: &App) -> anyhow::Result<HashMap<(String, NaiveDate), State>> {
    let db = app.db()?;
    let mut statement = db.prepare("SELECT source_table, day, state FROM v2_move_over_days")?;
    let mut rows = statement.query([])?;
    let mut states = HashMap::new();
    while let Some(row) = rows.next()? {
        let day: String = row.get(1)?;
        let state = match row.get::<_, String>(2)?.as_str() {
            "done" => State::Done,
            "started" => State::Started,
            _ => continue,
        };
        states.insert((row.get(0)?, day.parse()?), state);
    }
    Ok(states)
}

/// The days each table has rows of. An empty table is left out.
fn ranges(app: &App) -> anyhow::Result<HashMap<Table, Range>> {
    let mut ranges = HashMap::new();
    for table in Table::ALL {
        let range =
            range(app, table).with_context(|| format!("move-over bounds of {}", table.name()))?;
        ranges.extend(range.map(|range| (table, range)));
    }
    Ok(ranges)
}

fn range(app: &App, table: Table) -> anyhow::Result<Option<Range>> {
    let sql = format!(
        "SELECT count(*), {}, {} FROM {}",
        as_text("min(recorded_at)"),
        as_text("max(recorded_at)"),
        table.name()
    );
    let (count, first, last): (i64, Option<String>, Option<String>) =
        app.view(None)?
            .query_row(&sql, [], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?;
    let day = |time: Option<String>| time.as_deref().and_then(parse_time).map(day_of);
    Ok(day(first).zip(day(last)).filter(|_| count > 0))
}

fn day_of(time: DateTime<Utc>) -> NaiveDate {
    time.date_naive()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_newest_day_comes_first() {
        let day = |day| NaiveDate::from_ymd_opt(2024, 3, day).unwrap();
        assert!(days_back(day(3), day(1)).eq([day(3), day(2), day(1)]));
        assert_eq!(days_back(day(1), day(2)).count(), 0);
    }
}
