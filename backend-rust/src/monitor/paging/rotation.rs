use super::*;
use chrono::{Datelike, Duration, NaiveDate, NaiveDateTime, NaiveTime, Offset, TimeZone};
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

// Go's "15:04": one or two hour digits, exactly two minute digits.
fn clock(s: &str) -> Option<NaiveTime> {
    let (hour, minute) = s.split_once(':')?;
    let digits = |s: &str| s.bytes().all(|b| b.is_ascii_digit());
    if !matches!(hour.len(), 1 | 2) || minute.len() != 2 || !digits(hour) || !digits(minute) {
        return None;
    }
    NaiveTime::from_hms_opt(hour.parse().ok()?, minute.parse().ok()?, 0)
}
fn day(s: &str) -> Option<NaiveDate> {
    let shaped = s.len() == 10
        && s.bytes().enumerate().all(|(i, b)| {
            if i == 4 || i == 7 {
                b == b'-'
            } else {
                b.is_ascii_digit()
            }
        });
    if !shaped {
        return None;
    }
    NaiveDate::from_ymd_opt(
        s[..4].parse().ok()?,
        s[5..7].parse().ok()?,
        s[8..].parse().ok()?,
    )
}
pub fn timezone(s: &str) -> Result<Tz> {
    match s {
        "" => Err(validation("A timezone is required.")),
        "UTC" => Ok(Tz::UTC),
        "Local" => Ok(local()),
        _ => s
            .parse()
            .map_err(|_| validation(&format!("Unknown timezone {}.", quote(s)))),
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
fn shape(input: &Value) -> Result {
    let def = object(input)?;
    let mut layers = vec![];
    for layer in list(def, "layers")?.unwrap_or_default() {
        let layer = object(layer)?;
        let restrictions = match list(layer, "restrictions")? {
            Some(items) => {
                let mut rows = vec![];
                for r in items {
                    let r = object(r)?;
                    rows.push(json!({
                        "type":string(r, "type")?,
                        "startTime":string(r, "startTime")?,
                        "endTime":string(r, "endTime")?,
                        "startDay":integer(r, "startDay")?,
                        "endDay":integer(r, "endDay")?,
                    }));
                }
                json!(rows)
            }
            None => Value::Null,
        };
        layers.push(json!({
            "id":string(layer, "id")?,
            "name":string(layer, "name")?,
            "rotationType":string(layer, "rotationType")?,
            "handoffTime":string(layer, "handoffTime")?,
            "handoffDay":integer(layer, "handoffDay")?,
            "intervalDays":integer(layer, "intervalDays")?,
            "rotationStart":string(layer, "rotationStart")?,
            "userIds":integers(layer, "userIds")?,
            "restrictions":restrictions,
        }));
    }
    Ok(json!({"schemaVersion":integer(def, "schemaVersion")?,"layers":layers}))
}

fn layer(layer: &mut Value, index: usize) -> Result<()> {
    if text(layer, "id").is_empty() {
        layer["id"] = json!(format!("l_{}", &Uuid::new_v4().simple().to_string()[..8]))
    }
    if text(layer, "name").is_empty() {
        return Err(validation(&format!("Layer {} needs a name.", index + 1)));
    }
    let name = quote(text(layer, "name"));
    let fail = |what: &str| Err(validation(&format!("Layer {name} {what}")));
    let day_ok = |n: i64| (1..=7).contains(&n);
    match text(layer, "rotationType") {
        "daily" => {}
        "weekly" => {
            if !day_ok(number(layer, "handoffDay")) {
                return fail("needs a handoff day between Monday and Sunday.");
            }
        }
        "custom" => {
            if !(1..=365).contains(&number(layer, "intervalDays")) {
                return fail("needs a rotation interval between 1 and 365 days.");
            }
        }
        other => {
            return fail(&format!("has an unknown rotation type {}.", quote(other)));
        }
    }
    if clock(text(layer, "handoffTime")).is_none() {
        return fail("needs a handoff time in HH:MM format.");
    }
    if day(text(layer, "rotationStart")).is_none() {
        return fail("needs a rotation start date in YYYY-MM-DD format.");
    }
    let users = layer["userIds"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    if users.is_empty() {
        return fail("needs at least one member.");
    }
    if users.len() > 50 {
        return fail("can have at most 50 members.");
    }
    let mut seen = BTreeSet::new();
    if !users.iter().all(|u| seen.insert(u.as_i64())) {
        return fail("lists the same member twice.");
    }
    let restrictions = layer["restrictions"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    if restrictions.len() > 10 {
        return fail("can have at most 10 restrictions.");
    }
    for r in restrictions {
        let kind = text(r, "type");
        if !matches!(kind, "daily" | "weekly") {
            return fail(&format!(
                "has a restriction with unknown type {}.",
                quote(kind)
            ));
        }
        if clock(text(r, "startTime")).is_none() {
            return fail("has a restriction start time that is not HH:MM.");
        }
        if clock(text(r, "endTime")).is_none() {
            return fail("has a restriction end time that is not HH:MM.");
        }
        if kind == "weekly" && !(day_ok(number(r, "startDay")) && day_ok(number(r, "endDay"))) {
            return fail("has a weekly restriction with days outside Monday..Sunday.");
        }
    }
    Ok(())
}

pub fn canonical(db: &Connection, org: i64, input: &Value) -> Result {
    let mut def =
        shape(input).map_err(|_| validation("The schedule definition is not valid JSON."))?;
    let version = number(&def, "schemaVersion");
    if !matches!(version, 0 | 1) {
        return Err(validation(&format!(
            "Unsupported schedule schemaVersion {version}, this server supports schemaVersion 1."
        )));
    }
    def["schemaVersion"] = json!(1);
    let layers = def["layers"].as_array_mut().ok_or_else(invalid)?;
    if layers.len() > 20 {
        return Err(validation("A schedule can have at most 20 layers."));
    }
    for (i, item) in layers.iter_mut().enumerate() {
        layer(item, i)?;
    }
    for item in layers {
        for u in item["userIds"].as_array().into_iter().flatten() {
            if member(db, org, u.as_i64().unwrap_or(0), false).is_err() {
                return Err(validation(&format!(
                    "Layer \"{}\" includes someone who is not a member of the organization.",
                    text(item, "name")
                )));
            }
        }
    }
    Ok(def)
}

/// The offsets of a timezone from the host's database, which is what Go reads and what a system update
/// keeps current. The table compiled into this binary only serves a host without one.
struct Zone {
    compiled: Tz,
    host: Option<jiff::tz::TimeZone>,
}
impl Zone {
    fn new(tz: Tz) -> Self {
        Self {
            compiled: tz,
            host: jiff::tz::TimeZone::get(tz.name()).ok(),
        }
    }
    fn offset(&self, utc: NaiveDateTime) -> Duration {
        let at = jiff::Timestamp::from_second(utc.and_utc().timestamp()).ok();
        let seconds = match self.host.as_ref().zip(at) {
            Some((host, at)) => host.to_offset(at).seconds(),
            None => {
                let offset = self.compiled.offset_from_utc_datetime(&utc);
                offset.fix().local_minus_utc()
            }
        };
        Duration::seconds(seconds.into())
    }
    fn date(&self, at: Time) -> NaiveDate {
        (at.naive_utc() + self.offset(at.naive_utc())).date()
    }
}

// Match time.Date's second offset lookup when the first estimate crosses a DST boundary.
fn wall(tz: &Zone, date: NaiveDate, time: NaiveTime) -> Time {
    let civil = date.and_time(time);
    (civil - tz.offset(civil - tz.offset(civil))).and_utc()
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

fn render(layer: &Value, tz: &Zone, from: Time, to: Time) -> Result<Vec<Shift>> {
    let users = layer["userIds"]
        .as_array()
        .filter(|a| !a.is_empty())
        .ok_or_else(invalid)?;
    let handoff = clock(text(layer, "handoffTime")).ok_or_else(invalid)?;
    let mut anchor = day(text(layer, "rotationStart")).ok_or_else(invalid)?;
    let weekday = |d: NaiveDate| i64::from(d.weekday().number_from_monday());
    let days = match text(layer, "rotationType") {
        "weekly" => {
            anchor -= Duration::days((weekday(anchor) - number(layer, "handoffDay")).rem_euclid(7));
            7
        }
        "custom" => number(layer, "intervalDays").clamp(1, 365),
        _ => 1,
    };
    let start = tz.date(from);
    let end = tz.date(to);
    let mut windows = vec![];
    let restrictions = layer["restrictions"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    if restrictions.is_empty() {
        windows.push((from, to))
    }
    for r in restrictions {
        let first = clock(text(r, "startTime")).ok_or_else(invalid)?;
        let last = clock(text(r, "endTime")).ok_or_else(invalid)?;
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
    let tz = Zone::new(timezone(text(schedule, "timezone")).unwrap_or(Tz::UTC));
    let mut layers = vec![];
    let mut shifts = vec![];
    for layer in schedule["definition"]["layers"]
        .as_array()
        .into_iter()
        .flatten()
    {
        let items = render(layer, &tz, from, to)?;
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
        let at = |zone: &Zone| wall(zone, day, NaiveTime::MIN).to_rfc3339();
        assert_eq!(at(&zone), "2024-07-01T03:00:00+00:00");
        zone.host = None;
        assert_eq!(at(&zone), "2024-07-01T04:00:00+00:00");
    }
}
