//! Who is on call when: the layers of a schedule, the rotation within each, and the overrides on top.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{
    DateTime, Datelike, NaiveDate, NaiveDateTime, NaiveTime, Offset, TimeDelta, TimeZone, Utc,
};
use chrono_tz::Tz;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::is_member;
use crate::{
    Connection,
    error::{Error, Result, internal, validation},
    json,
};

const SCHEMA_VERSION: i64 = 1;
const MAX_LAYERS: usize = 20;
const MAX_MEMBERS: usize = 50;
const MAX_RESTRICTIONS: usize = 10;

type Time = DateTime<Utc>;

/// The document a schedule is stored as.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Definition {
    schema_version: i64,
    #[serde(deserialize_with = "json::or_default")]
    pub layers: Vec<Layer>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Layer {
    id: String,
    name: String,
    /// `daily`, `weekly` or `custom`.
    rotation_type: String,
    handoff_time: String,
    /// Of a weekly rotation, from Monday as 1.
    handoff_day: i64,
    /// Of a custom rotation.
    interval_days: i64,
    rotation_start: String,
    #[serde(deserialize_with = "json::or_default")]
    user_ids: Vec<i64>,
    /// When the layer applies. Without any it always does.
    #[serde(deserialize_with = "json::or_default")]
    restrictions: Vec<Restriction>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Restriction {
    /// `daily` or `weekly`.
    #[serde(rename = "type")]
    kind: String,
    start_time: String,
    end_time: String,
    start_day: i64,
    end_day: i64,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Shift {
    pub user_id: i64,
    layer_id: String,
    pub start: Time,
    pub end: Time,
    is_override: bool,
}

/// Somebody who stands in, whatever the layers say.
pub struct StandIn {
    pub user: i64,
    pub start: Time,
    pub end: Time,
}

/// `HH:MM`
fn clock(text: &str) -> Option<NaiveTime> {
    let (_, minutes) = text.split_once(':')?;
    let time = NaiveTime::parse_from_str(text, "%H:%M").ok()?;
    (minutes.len() == 2).then_some(time)
}

/// `YYYY-MM-DD`
fn day(text: &str) -> Option<NaiveDate> {
    let date = NaiveDate::parse_from_str(text, "%Y-%m-%d").ok()?;
    (text.len() == 10).then_some(date)
}

pub fn timezone(name: &str) -> Result<Tz> {
    name.parse()
        .map_err(|_| validation(&format!("Unknown timezone {name:?}.")))
}

impl Definition {
    /// Checks a definition before it is stored, and names the layers that have no id yet.
    pub fn check(&mut self, db: &Connection, org: i64) -> Result<()> {
        let version = self.schema_version;
        if !matches!(version, 0 | SCHEMA_VERSION) {
            return Err(validation(&format!(
                "Unsupported schedule schemaVersion {version}, this server supports schemaVersion {SCHEMA_VERSION}."
            )));
        }
        self.schema_version = SCHEMA_VERSION;
        if self.layers.len() > MAX_LAYERS {
            return Err(validation("A schedule can have at most 20 layers."));
        }
        for (index, layer) in self.layers.iter_mut().enumerate() {
            if layer.name.is_empty() {
                return Err(validation(&format!("Layer {} needs a name.", index + 1)));
            }
            if let Err(problem) = layer.check() {
                return Err(validation(&format!("Layer {:?} {problem}", layer.name)));
            }
            if layer.id.is_empty() {
                layer.id = format!("l_{}", &Uuid::new_v4().simple().to_string()[..8]);
            }
        }
        for layer in &self.layers {
            for user in &layer.user_ids {
                if !is_member(db, org, *user)? {
                    return Err(validation(&format!(
                        "Layer {:?} includes someone who is not a member of the organization.",
                        layer.name
                    )));
                }
            }
        }
        Ok(())
    }
}

impl Layer {
    /// Says what is wrong with it, after `Layer "Nights" `.
    fn check(&self) -> Result<(), String> {
        fn ensure(fine: bool, problem: &str) -> Result<(), String> {
            if fine { Ok(()) } else { Err(problem.into()) }
        }
        match self.rotation_type.as_str() {
            "daily" => {}
            "weekly" => ensure(
                (1..=7).contains(&self.handoff_day),
                "needs a handoff day between Monday and Sunday.",
            )?,
            "custom" => ensure(
                (1..=365).contains(&self.interval_days),
                "needs a rotation interval between 1 and 365 days.",
            )?,
            other => return Err(format!("has an unknown rotation type {other:?}.")),
        }
        ensure(
            clock(&self.handoff_time).is_some(),
            "needs a handoff time in HH:MM format.",
        )?;
        ensure(
            day(&self.rotation_start).is_some(),
            "needs a rotation start date in YYYY-MM-DD format.",
        )?;
        let users = &self.user_ids;
        ensure(!users.is_empty(), "needs at least one member.")?;
        ensure(users.len() <= MAX_MEMBERS, "can have at most 50 members.")?;
        let distinct = users.iter().collect::<BTreeSet<_>>().len();
        ensure(distinct == users.len(), "lists the same member twice.")?;
        ensure(
            self.restrictions.len() <= MAX_RESTRICTIONS,
            "can have at most 10 restrictions.",
        )?;
        for restriction in &self.restrictions {
            let kind = restriction.kind.as_str();
            if !matches!(kind, "daily" | "weekly") {
                return Err(format!("has a restriction with unknown type {kind:?}."));
            }
            ensure(
                clock(&restriction.start_time).is_some(),
                "has a restriction start time that is not HH:MM.",
            )?;
            ensure(
                clock(&restriction.end_time).is_some(),
                "has a restriction end time that is not HH:MM.",
            )?;
            let days = [restriction.start_day, restriction.end_day];
            ensure(
                kind == "daily" || days.iter().all(|day| (1..=7).contains(day)),
                "has a weekly restriction with days outside Monday..Sunday.",
            )?;
        }
        Ok(())
    }

    /// Who has this layer between `from` and `to`.
    fn shifts(&self, zone: &Zone, from: Time, to: Time) -> Result<Vec<Shift>> {
        self.check().map_err(|problem| broken(&problem))?;
        let read = || clock(&self.handoff_time).zip(day(&self.rotation_start));
        let (handoff, mut anchor) = read().ok_or_else(|| broken("no start"))?;
        let turn = match self.rotation_type.as_str() {
            "weekly" => {
                let past = (weekday(anchor) - self.handoff_day).rem_euclid(7);
                anchor -= TimeDelta::days(past);
                7
            }
            "custom" => self.interval_days,
            _ => 1,
        };
        let (first, last) = (zone.date(from), zone.date(to));
        let windows = if self.restrictions.is_empty() {
            vec![(from, to)]
        } else {
            let mut windows = vec![];
            for restriction in &self.restrictions {
                windows.extend(restriction.windows(zone, from, to)?);
            }
            windows
        };
        let mut shifts = vec![];
        // The turn before the first day may still be running when it starts.
        let turns = (first - anchor).num_days().div_euclid(turn) - 1
            ..=(last - anchor).num_days().div_euclid(turn);
        for number in turns {
            let date = anchor + TimeDelta::days(number * turn);
            let start = zone.at(date, handoff);
            let end = zone.at(date + TimeDelta::days(turn), handoff);
            let position = number.rem_euclid(self.user_ids.len() as i64) as usize;
            for &(opens, closes) in &windows {
                let (start, end) = (start.max(opens), end.min(closes));
                if start < end {
                    shifts.push(Shift {
                        user_id: self.user_ids[position],
                        layer_id: self.id.clone(),
                        start,
                        end,
                        is_override: false,
                    });
                }
            }
        }
        Ok(joined(shifts))
    }
}

impl Restriction {
    fn windows(&self, zone: &Zone, from: Time, to: Time) -> Result<Vec<(Time, Time)>> {
        let read = || clock(&self.start_time).zip(clock(&self.end_time));
        let (opens, closes) = read().ok_or_else(|| broken("a restriction without times"))?;
        let weekly = self.kind == "weekly";
        let mut days = if weekly {
            (self.end_day - self.start_day).rem_euclid(7)
        } else {
            0
        };
        if days == 0 && closes <= opens {
            days = if weekly { 7 } else { 1 };
        }
        // A window that opened up to a week before the range can reach into it.
        let first = zone.date(from) - TimeDelta::days(7);
        let dates = first.iter_days().take_while(|date| *date <= zone.date(to));
        Ok(dates
            .filter(|date| !weekly || weekday(*date) == self.start_day)
            .map(|date| {
                let end = zone.at(date + TimeDelta::days(days), closes);
                (zone.at(date, opens).max(from), end.min(to))
            })
            .filter(|(start, end)| start < end)
            .collect())
    }
}

fn weekday(date: NaiveDate) -> i64 {
    date.weekday().number_from_monday().into()
}

/// Only a definition that skipped [`Definition::check`] comes to this.
fn broken(problem: &str) -> Error {
    internal(format!("the stored schedule cannot be read: {problem}"))
}

/// A timezone. Its rules come from the host, which a system update keeps current. The ones compiled
/// into this binary only serve a host that has none.
struct Zone {
    compiled: Tz,
    host: Option<jiff::tz::TimeZone>,
}

impl Zone {
    fn new(zone: Tz) -> Self {
        Self {
            compiled: zone,
            host: jiff::tz::TimeZone::get(zone.name()).ok(),
        }
    }

    fn offset(&self, utc: NaiveDateTime) -> TimeDelta {
        let at = jiff::Timestamp::from_second(utc.and_utc().timestamp()).ok();
        let seconds = match self.host.as_ref().zip(at) {
            Some((host, at)) => host.to_offset(at).seconds(),
            None => {
                let offset = self.compiled.offset_from_utc_datetime(&utc);
                offset.fix().local_minus_utc()
            }
        };
        TimeDelta::seconds(seconds.into())
    }

    fn date(&self, at: Time) -> NaiveDate {
        (at.naive_utc() + self.offset(at.naive_utc())).date()
    }

    /// When the clocks there show this time. The offset is looked up twice, because the first guess
    /// can lie on the other side of a clock change.
    fn at(&self, date: NaiveDate, time: NaiveTime) -> Time {
        let shown = date.and_time(time);
        (shown - self.offset(shown - self.offset(shown))).and_utc()
    }
}

/// Makes one shift of those that follow each other without a change.
fn joined(mut shifts: Vec<Shift>) -> Vec<Shift> {
    shifts.sort_by_key(|shift| shift.start);
    let mut out: Vec<Shift> = vec![];
    for shift in shifts {
        match out.last_mut() {
            Some(last)
                if last.end >= shift.start
                    && last.user_id == shift.user_id
                    && last.layer_id == shift.layer_id
                    && last.is_override == shift.is_override =>
            {
                last.end = last.end.max(shift.end);
            }
            _ => out.push(shift),
        }
    }
    out
}

#[derive(Serialize)]
pub struct LayerShifts {
    id: String,
    name: String,
    pub shifts: Vec<Shift>,
}

pub struct Resolved {
    pub layers: Vec<LayerShifts>,
    /// With at most one person at any time.
    pub shifts: Vec<Shift>,
}

/// Who is on call between `from` and `to`. A later layer wins over an earlier one, a stand-in over
/// every layer, and a later stand-in over an earlier one.
pub fn resolve(
    definition: &Definition,
    zone: &str,
    stand_ins: &[StandIn],
    from: Time,
    to: Time,
) -> Result<Resolved> {
    let zone = Zone::new(zone.parse().unwrap_or(Tz::UTC));
    let mut layers = vec![];
    let mut candidates = vec![];
    for layer in &definition.layers {
        let shifts = layer.shifts(&zone, from, to)?;
        candidates.extend(shifts.iter().cloned());
        layers.push(LayerShifts {
            id: layer.id.clone(),
            name: layer.name.clone(),
            shifts,
        });
    }
    candidates.extend(stand_ins.iter().filter_map(|stand_in| {
        let (start, end) = (from.max(stand_in.start), to.min(stand_in.end));
        (start < end).then(|| Shift {
            user_id: stand_in.user,
            layer_id: String::new(),
            start,
            end,
            is_override: true,
        })
    }));
    Ok(Resolved {
        layers,
        shifts: strongest(&candidates),
    })
}

/// Cuts shifts that overlap to those of the strongest at each time, which is the last in the list.
fn strongest(candidates: &[Shift]) -> Vec<Shift> {
    let mut changes = BTreeMap::<Time, Vec<(usize, bool)>>::new();
    for (index, shift) in candidates.iter().enumerate() {
        changes.entry(shift.start).or_default().push((index, true));
        changes.entry(shift.end).or_default().push((index, false));
    }
    let mut running = BTreeSet::new();
    let mut shifts = vec![];
    let mut since = None;
    for (at, changes) in changes {
        if let Some((index, start)) = running.last().zip(since) {
            let shift: &Shift = &candidates[*index];
            shifts.push(Shift {
                start,
                end: at,
                ..shift.clone()
            });
        }
        for (index, starts) in changes {
            if starts {
                running.insert(index);
            } else {
                running.remove(&index);
            }
        }
        since = Some(at);
    }
    joined(shifts)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_host_decides_the_offset_of_a_zone() {
        let day = NaiveDate::from_ymd_opt(2024, 7, 1).unwrap();
        let mut zone = Zone {
            compiled: Tz::America__New_York,
            host: jiff::tz::TimeZone::posix("XXX3").ok(),
        };
        let at = |zone: &Zone| zone.at(day, NaiveTime::MIN).to_rfc3339();
        assert_eq!(at(&zone), "2024-07-01T03:00:00+00:00");
        zone.host = None;
        assert_eq!(at(&zone), "2024-07-01T04:00:00+00:00");
    }

    #[test]
    fn a_stand_in_relieves_the_layers() {
        let time = |hour| {
            let day = NaiveDate::from_ymd_opt(2026, 1, 5).unwrap();
            day.and_hms_opt(hour, 0, 0).unwrap().and_utc()
        };
        let layer = Layer {
            id: "l".into(),
            name: "Core".into(),
            rotation_type: "daily".into(),
            handoff_time: "12:00".into(),
            rotation_start: "2026-01-01".into(),
            user_ids: vec![1, 2],
            ..Layer::default()
        };
        let definition = Definition {
            layers: vec![layer],
            ..Definition::default()
        };
        let stand_in = StandIn {
            user: 9,
            start: time(10),
            end: time(14),
        };
        let resolved = resolve(&definition, "UTC", &[stand_in], time(8), time(20)).unwrap();
        let users = |shifts: &[Shift]| shifts.iter().map(|shift| shift.user_id).collect::<Vec<_>>();
        assert_eq!(users(&resolved.layers[0].shifts), [2, 1]);
        assert_eq!(users(&resolved.shifts), [2, 9, 1]);
        assert_eq!(resolved.shifts[1].end, time(14));
    }

    #[test]
    fn times_and_dates_have_one_form() {
        assert!(clock("09:30").is_some() && clock("9:30").is_some());
        assert!(clock("9:5").is_none() && clock("24:00").is_none());
        assert!(day("2026-02-28").is_some());
        assert!(day("2026-2-28").is_none() && day("2026-02-30").is_none());
    }
}
