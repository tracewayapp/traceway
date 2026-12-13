use super::*;
use chrono::{Datelike, Duration, NaiveDate, NaiveTime, Offset, TimeZone};
use chrono_tz::Tz;
use std::collections::{BTreeMap, BTreeSet};

type Time = DateTime<Utc>;
#[derive(Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Shift {
    pub user_id: i64,
    layer_id: String,
    pub start: Time,
    pub end: Time,
    is_override: bool,
}

fn clock(s: &str) -> Result<NaiveTime> {
    if s.len() != 5 {
        return Err(validation("Time must use HH:MM"));
    }
    NaiveTime::parse_from_str(s, "%H:%M")
        .map_err(|_| validation("Invalid handoff or restriction time"))
}
fn day(s: &str) -> Result<NaiveDate> {
    NaiveDate::parse_from_str(s, "%Y-%m-%d").map_err(|_| validation("Invalid rotation start date"))
}
pub fn timezone(s: &str) -> Result<Tz> {
    match s {
        "" => Err(validation("A timezone is required.")),
        "UTC" => Ok(Tz::UTC),
        "Local" => Ok(local()),
        _ => s
            .parse()
            .map_err(|_| validation(&format!("Unknown timezone {s:?}."))),
    }
}
// Go's "Local" is the zone of TZ, else of /etc/localtime, else UTC.
fn local() -> Tz {
    match env::var("TZ") {
        Ok(name) => name.trim_start_matches(':').parse().unwrap_or(Tz::UTC),
        Err(_) => std::fs::read_link("/etc/localtime")
            .ok()
            .and_then(|path| {
                let path = path.to_string_lossy().into_owned();
                let (_, name) = path.split_once("zoneinfo/")?;
                name.parse().ok()
            })
            .unwrap_or(Tz::UTC),
    }
}
pub fn canonical(db: &Connection, org: i64, input: &Value) -> Result {
    let mut def = input.clone();
    if def.is_null() {
        def = json!({})
    }
    if !def.is_object() || !matches!(number(&def, "schemaVersion"), 0 | 1) {
        return Err(validation("Unsupported schedule schemaVersion"));
    }
    def["schemaVersion"] = json!(1);
    if def["layers"].is_null() {
        def["layers"] = json!([])
    }
    let layers = def["layers"]
        .as_array_mut()
        .filter(|l| l.len() <= 20)
        .ok_or_else(|| validation("A schedule can have at most 20 layers"))?;
    for layer in layers {
        if text(layer, "name").is_empty() {
            return Err(validation("Each layer needs a name"));
        }
        if text(layer, "id").is_empty() {
            layer["id"] = json!(format!("l_{}", &Uuid::new_v4().simple().to_string()[..8]))
        }
        for field in ["intervalDays", "handoffDay"] {
            layer[field] = json!(number(layer, field))
        }
        let day_ok = |n: i64| (1..=7).contains(&n);
        match text(layer, "rotationType") {
            "daily" => {}
            "weekly" if day_ok(number(layer, "handoffDay")) => {}
            "custom" if (1..=365).contains(&number(layer, "intervalDays")) => {}
            _ => return Err(validation("Invalid rotation or handoff day")),
        }
        clock(text(layer, "handoffTime"))?;
        day(text(layer, "rotationStart"))?;
        let ids = layer["userIds"]
            .as_array()
            .filter(|a| (1..=50).contains(&a.len()))
            .ok_or_else(|| validation("A layer needs 1 to 50 members"))?;
        let mut seen = BTreeSet::new();
        for v in ids {
            let u = v.as_i64().ok_or_else(invalid)?;
            if !seen.insert(u) || member(db, org, u, false).is_err() {
                return Err(validation("Invalid or duplicate layer member"));
            }
        }
        if layer["restrictions"].is_null() {
            continue;
        }
        let restrictions = layer["restrictions"]
            .as_array_mut()
            .filter(|r| r.len() <= 10)
            .ok_or_else(|| validation("A layer can have at most 10 restrictions"))?;
        for r in restrictions {
            for k in ["startTime", "endTime"] {
                clock(text(r, k))?;
            }
            for k in ["startDay", "endDay"] {
                r[k] = json!(number(r, k));
            }
            match text(r, "type") {
                "daily" => {}
                "weekly" if day_ok(number(r, "startDay")) && day_ok(number(r, "endDay")) => {}
                _ => return Err(validation("Invalid restriction")),
            }
        }
    }
    Ok(def)
}

// Match time.Date's second offset lookup when the first estimate crosses a DST boundary.
fn wall(tz: Tz, date: NaiveDate, time: NaiveTime) -> Time {
    let civil = date.and_time(time);
    let offset = |d| {
        Duration::seconds(
            tz.offset_from_utc_datetime(&d)
                .fix()
                .local_minus_utc()
                .into(),
        )
    };
    (civil - offset(civil - offset(civil))).and_utc()
}

fn coalesce(mut shifts: Vec<Shift>) -> Vec<Shift> {
    shifts.sort_by_key(|s| s.start);
    let mut out: Vec<Shift> = vec![];
    for s in shifts {
        if let Some(last) = out.last_mut()
            && last.end >= s.start
            && last.user_id == s.user_id
            && last.layer_id == s.layer_id
            && last.is_override == s.is_override
        {
            last.end = last.end.max(s.end)
        } else {
            out.push(s)
        }
    }
    out
}

fn render(layer: &Value, tz: Tz, from: Time, to: Time) -> Result<Vec<Shift>> {
    let users = layer["userIds"]
        .as_array()
        .filter(|a| !a.is_empty())
        .ok_or_else(invalid)?;
    let handoff = clock(text(layer, "handoffTime"))?;
    let mut anchor = day(text(layer, "rotationStart"))?;
    let weekday = |d: NaiveDate| i64::from(d.weekday().number_from_monday());
    let days = match text(layer, "rotationType") {
        "weekly" => {
            anchor -= Duration::days((weekday(anchor) - number(layer, "handoffDay")).rem_euclid(7));
            7
        }
        "custom" => number(layer, "intervalDays").clamp(1, 365),
        _ => 1,
    };
    let start = from.with_timezone(&tz).date_naive();
    let end = to.with_timezone(&tz).date_naive();
    let mut windows = vec![];
    let restrictions = layer["restrictions"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    if restrictions.is_empty() {
        windows.push((from, to))
    }
    for r in restrictions {
        let first = clock(text(r, "startTime"))?;
        let last = clock(text(r, "endTime"))?;
        let weekly = r["type"] == "weekly";
        let mut delta = if weekly {
            (number(r, "endDay") - number(r, "startDay")).rem_euclid(7)
        } else {
            0
        };
        if delta == 0 && last <= first {
            delta = if weekly { 7 } else { 1 }
        }
        for d in -7..=(end - start).num_days() {
            let this = start + Duration::days(d);
            if weekly && weekday(this) != number(r, "startDay") {
                continue;
            }
            let a = wall(tz, this, first).max(from);
            let b = wall(tz, this + Duration::days(delta), last).min(to);
            if a < b {
                windows.push((a, b))
            }
        }
    }
    let mut shifts = vec![];
    for k in ((start - anchor).num_days().div_euclid(days) - 1)
        ..=(end - anchor).num_days().div_euclid(days)
    {
        let first = anchor + Duration::days(k * days);
        let a = wall(tz, first, handoff);
        let b = wall(tz, first + Duration::days(days), handoff);
        for &(l, r) in &windows {
            if l < b && a < r && a < b {
                shifts.push(Shift {
                    start: a.max(l),
                    end: b.min(r),
                    user_id: users[k.rem_euclid(users.len() as i64) as usize]
                        .as_i64()
                        .ok_or_else(invalid)?,
                    layer_id: text(layer, "id").into(),
                    is_override: false,
                })
            }
        }
    }
    Ok(coalesce(shifts))
}

pub fn resolve(
    schedule: &Value,
    overrides: &[Value],
    from: Time,
    to: Time,
) -> Result<(Vec<Value>, Vec<Shift>)> {
    let tz = timezone(text(schedule, "timezone")).unwrap_or(Tz::UTC);
    let mut layers = vec![];
    let mut shifts = vec![];
    for layer in schedule["definition"]["layers"]
        .as_array()
        .into_iter()
        .flatten()
    {
        let items = render(layer, tz, from, to)?;
        layers.push(json!({"id":layer["id"],"name":layer["name"],"shifts":items}));
        shifts.extend(items);
    }
    for o in overrides {
        let start = from.max(date(text(o, "startAt"))?);
        let end = to.min(date(text(o, "endAt"))?);
        if start < end {
            shifts.push(Shift {
                start,
                end,
                user_id: number(o, "userId"),
                layer_id: String::new(),
                is_override: true,
            })
        }
    }
    // Later layers and then newer overrides have the largest active index.
    let mut boundaries = BTreeMap::<Time, Vec<(usize, bool)>>::new();
    for (i, s) in shifts.iter().enumerate() {
        boundaries.entry(s.start).or_default().push((i, true));
        boundaries.entry(s.end).or_default().push((i, false));
    }
    let mut active = BTreeSet::<usize>::new();
    let mut out = vec![];
    let mut last = from;
    for (t, events) in boundaries {
        if let Some(&i) = active.last() {
            out.push(Shift {
                start: last,
                end: t,
                ..shifts[i].clone()
            })
        }
        for (i, opening) in events {
            if opening {
                active.insert(i);
            } else {
                active.remove(&i);
            }
        }
        last = t;
    }
    Ok((layers, coalesce(out)))
}
