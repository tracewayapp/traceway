//! Moves one day of one table, a slice of time after the other.

use std::{
    cell::Cell,
    collections::HashSet,
    sync::atomic::{AtomicBool, Ordering},
    time::{Duration, Instant},
};

use anyhow::ensure;
use chrono::{DateTime, DurationRound, NaiveDate, NaiveTime, TimeDelta, Utc};
use uuid::Uuid;

use super::{
    convert::{Converted, Owners, Span, convert},
    identity::nanoseconds,
    log,
    pass::{State, save},
};
use crate::{
    app::App,
    db::telemetry::{self, Connection, Inserts},
    repositories::telemetry::legacy_traces::{
        self, Between, Entity, Legacy, LegacyKind, Page, Table,
    },
};

const REPORT_EVERY: Duration = Duration::from_secs(10);
/// How many ids one statement looks for.
const CHUNK: usize = 500;
const SECOND: TimeDelta = TimeDelta::seconds(1);
const DAY: TimeDelta = TimeDelta::days(1);
const FIRST_SLICE: TimeDelta = TimeDelta::hours(1);

pub struct Mover<'a> {
    pub app: &'a App,
    pub table: Table,
    pub day: NaiveDate,
    /// Some of the day may have been moved before.
    pub is_resumed: bool,
    pub page: usize,
    pub stop: &'a AtomicBool,
}

/// A stretch of time, without its end.
#[derive(Clone, Copy)]
struct Slice {
    from: DateTime<Utc>,
    to: DateTime<Utc>,
}

impl Slice {
    fn length(self) -> TimeDelta {
        self.to - self.from
    }

    fn widened(self, by: TimeDelta) -> Self {
        Self {
            from: self.from - by,
            to: self.to + by,
        }
    }

    fn including(self, time: DateTime<Utc>) -> Self {
        Self {
            from: self.from.min(time),
            to: self.to.max(time),
        }
    }

    /// The same in whole seconds, for a store that keeps less of a time than it is given.
    fn rounded_out(self) -> Self {
        Self {
            from: self.from.duration_trunc(SECOND).unwrap_or(self.from),
            to: self.to + SECOND,
        }
    }

    fn between(self) -> Between {
        [self.from, self.to]
    }
}

/// What tells the entities of a table apart, with the time as exact as the store keeps it.
type Occurrence = (Uuid, Uuid, String, String, i64);
type SpanKey = (Uuid, String, String);

impl Mover<'_> {
    /// Moves the day, and tells how many old rows it had.
    pub fn run(&self) -> anyhow::Result<usize> {
        let start = self.day.and_time(NaiveTime::MIN).and_utc();
        let end = start + DAY;
        let progress = Progress::new(self);
        let mut width = FIRST_SLICE;
        let mut from = start;
        while from < end {
            self.check_stop()?;
            let slice = Slice {
                from,
                to: (from + width).min(end),
            };
            let moved = if slice.length() > SECOND {
                let Some(rows) = self.fitting(slice)? else {
                    let half = (slice.length() / 2).num_seconds().max(1);
                    width = TimeDelta::seconds(half);
                    continue;
                };
                let moved = rows.len();
                self.move_rows(rows, slice)?;
                progress.add(moved)?;
                moved
            } else {
                self.move_pages(slice, &progress)?
            };
            from = slice.to;
            // After a busy second, the slices of a quiet stretch grow again.
            if moved * 2 <= self.page {
                width = (width * 2).min(DAY);
            }
        }
        Ok(progress.total.get())
    }

    fn check_stop(&self) -> anyhow::Result<()> {
        ensure!(!self.stop.load(Ordering::Relaxed), "move-over cancelled");
        Ok(())
    }

    /// The rows of a slice, or nothing when they do not fit into a page. They have no order, so rows
    /// of a full page could be any.
    fn fitting(&self, slice: Slice) -> anyhow::Result<Option<Vec<Legacy>>> {
        let rows = self.rows_of(slice, &Page::First(self.page))?;
        Ok((rows.len() < self.page).then_some(rows))
    }

    /// Moves a second page by page.
    fn move_pages(&self, slice: Slice, progress: &Progress) -> anyhow::Result<usize> {
        let mut moved = 0;
        loop {
            self.check_stop()?;
            let page = Page::Ordered {
                size: self.page,
                offset: moved,
            };
            let rows = self.rows_of(slice, &page)?;
            let count = rows.len();
            self.move_rows(rows, slice)?;
            moved += count;
            progress.add(count)?;
            if count < self.page {
                return Ok(moved);
            }
        }
    }

    fn rows_of(&self, slice: Slice, page: &Page) -> anyhow::Result<Vec<Legacy>> {
        let db = self.app.view(None)?;
        legacy_traces::list(&db, self.table, slice.between(), page)
    }

    /// Reads what belongs to many ids, a chunk of them at a time.
    fn look_up<T>(
        &self,
        ids: &[String],
        read: impl Fn(&Connection, &[String]) -> anyhow::Result<Vec<T>>,
    ) -> anyhow::Result<Vec<T>> {
        let mut found = vec![];
        for chunk in ids.chunks(CHUNK) {
            let db = self.app.view(None)?;
            found.extend(read(&db, chunk)?);
        }
        Ok(found)
    }

    fn move_rows(&self, rows: Vec<Legacy>, slice: Slice) -> anyhow::Result<()> {
        if rows.is_empty() {
            return Ok(());
        }
        let owners = self.owners(&rows, slice)?;
        let mut converted: Vec<_> = rows
            .into_iter()
            .map(|row| convert(self.table, row, &owners))
            .collect();
        if self.is_resumed {
            self.drop_moved(&mut converted)?;
        }
        self.store(converted)
    }

    /// The runs that exceptions and spans belong to, which may have been recorded on another day.
    fn owners(&self, rows: &[Legacy], slice: Slice) -> anyhow::Result<Owners> {
        let ids: HashSet<_> = rows
            .iter()
            .filter_map(|row| match &row.kind {
                LegacyKind::Run { .. } => None,
                LegacyKind::Exception { owner, .. } => Uuid::parse_str(owner).ok(),
                LegacyKind::Span { owner, .. } => Some(*owner),
            })
            .map(|id| id.to_string())
            .collect();
        let ids: Vec<_> = ids.into_iter().collect();
        let between = slice.widened(DAY).between();
        let mut owners = Owners::default();
        for table in Table::RUNS {
            let runs =
                self.look_up(&ids, |db, ids| legacy_traces::find(db, table, ids, between))?;
            for run in runs {
                owners.add(table, run);
            }
        }
        Ok(owners)
    }

    /// Leaves out what an earlier pass has written. An entity vouches for its span, see `store`.
    fn drop_moved(&self, rows: &mut Vec<Converted>) -> anyhow::Result<()> {
        let entities: Vec<_> = rows.iter().filter_map(|row| row.entity.as_ref()).collect();
        let moved = self.moved_entities(&entities)?;
        rows.retain(|row| {
            let entity = row.entity.as_ref();
            entity.is_none_or(|entity| !moved.contains(&self.occurrence(entity)))
        });
        let spans: Vec<_> = rows.iter().filter_map(|row| row.span.as_ref()).collect();
        let moved = self.moved_spans(&spans)?;
        for row in rows {
            row.span.take_if(|span| moved.contains(&span_key(span)));
        }
        Ok(())
    }

    fn occurrence(&self, entity: &Entity) -> Occurrence {
        (
            entity.project,
            entity.id,
            entity.trace.clone(),
            entity.span.clone(),
            stored_time(self.table, entity.at),
        )
    }

    fn moved_entities(&self, entities: &[&Entity]) -> anyhow::Result<HashSet<Occurrence>> {
        let Some(slice) = span_of(entities.iter().map(|entity| entity.at)) else {
            return Ok(HashSet::new());
        };
        let ids: Vec<_> = entities
            .iter()
            .map(|entity| entity.id.to_string())
            .collect();
        let between = slice.rounded_out().between();
        let moved = self.look_up(&ids, |db, ids| {
            legacy_traces::moved(db, self.table, ids, between)
        })?;
        let moved = moved.into_iter().map(|row| {
            let at = stored_time(self.table, row.at);
            (row.project, row.id, row.trace, row.span, at)
        });
        Ok(moved.collect())
    }

    fn moved_spans(&self, spans: &[&Span]) -> anyhow::Result<HashSet<SpanKey>> {
        let Some(slice) = span_of(spans.iter().map(|span| span.start)) else {
            return Ok(HashSet::new());
        };
        let traces: HashSet<_> = spans.iter().map(|span| span.trace.clone()).collect();
        let traces: Vec<_> = traces.into_iter().collect();
        let between = slice.rounded_out().between();
        let moved = self.look_up(&traces, |db, traces| {
            legacy_traces::moved_spans(db, traces, between)
        })?;
        Ok(moved.into_iter().collect())
    }

    fn store(&self, rows: Vec<Converted>) -> anyhow::Result<()> {
        let mut db = self.app.store()?;
        let transaction = db.transaction()?;
        let inserts = Inserts::new(&transaction);
        for Converted { entity, span } in rows {
            if let Some(span) = span {
                span.insert(&inserts)?;
            }
            if let Some(entity) = entity {
                entity.insert(&inserts)?;
            }
        }
        inserts.finish()?;
        // An entity that is stored stands for its span too when the day is resumed.
        telemetry::commit_in_order(transaction, &["spans_v2"])?;
        Ok(())
    }
}

fn span_key(span: &Span) -> SpanKey {
    (span.project, span.trace.clone(), span.id.clone())
}

/// The stretch between the first and the last of some times.
fn span_of(mut times: impl Iterator<Item = DateTime<Utc>>) -> Option<Slice> {
    let first = times.next()?;
    let slice = Slice {
        from: first,
        to: first,
    };
    Some(times.fold(slice, Slice::including))
}

/// A time in nanoseconds, as exact as the V2 table of `table` keeps it.
fn stored_time(table: Table, time: DateTime<Utc>) -> i64 {
    let precision = table.precision();
    let time = nanoseconds(time);
    time - time.rem_euclid(precision)
}

/// Counts the rows of a day, and notes them now and then.
struct Progress<'a> {
    mover: &'a Mover<'a>,
    total: Cell<usize>,
    started: Instant,
    reported: Cell<Instant>,
}

impl<'a> Progress<'a> {
    fn new(mover: &'a Mover<'a>) -> Self {
        let started = Instant::now();
        Self {
            mover,
            total: Cell::default(),
            started,
            reported: Cell::new(started),
        }
    }

    fn add(&self, rows: usize) -> anyhow::Result<()> {
        let total = self.total.get() + rows;
        self.total.set(total);
        if self.reported.get().elapsed() < REPORT_EVERY {
            return Ok(());
        }
        self.reported.set(Instant::now());
        let Mover {
            app, table, day, ..
        } = self.mover;
        save(app, *table, *day, State::Started, total)?;
        log(&format!(
            "{day} {}: in progress, {total} source rows processed in {:?}",
            table.name(),
            self.started.elapsed()
        ));
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_slice_grows_to_what_it_must_hold() {
        let at = |millis: i64| DateTime::from_timestamp_millis(1_714_557_600_000 + millis).unwrap();
        let slice = span_of([at(2500), at(1200), at(1900)].into_iter()).unwrap();
        assert_eq!((slice.from, slice.to), (at(1200), at(2500)));
        let rounded = slice.rounded_out();
        assert_eq!((rounded.from, rounded.to), (at(1000), at(3500)));
        assert!(span_of([].into_iter()).is_none());
    }
}
