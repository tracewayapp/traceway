//! Times. A layout is written as the time 2006-01-02 15:04:05 -0700 looks in it, as Loki's users know
//! it from Go.

use std::sync::LazyLock;

use chrono::{DateTime, FixedOffset, NaiveDate, NaiveDateTime, TimeZone, Utc};
use chrono_tz::Tz;
use regex::{Captures, Regex};

use super::{Function, Value, get, text};

pub fn named(name: &str) -> Option<Function> {
    let function: Function = match name {
        "now" => |_, _| Ok(Utc::now().into()),
        "unixEpoch" => |_, args| Ok(time(args, 0)?.timestamp().to_string().into()),
        "unixEpochMillis" => |_, args| Ok(time(args, 0)?.timestamp_millis().to_string().into()),
        "unixEpochNanos" => |_, args| {
            let nanoseconds = time(args, 0)?.timestamp_nanos_opt();
            let nanoseconds = nanoseconds.ok_or("the time is out of range")?;
            Ok(nanoseconds.to_string().into())
        },
        "date" => |_, args| {
            let format = layout(&text(args, 0)?);
            Ok(time(args, 1)?.format(&format).to_string().into())
        },
        "toDate" => |_, args| Ok(read(&text(args, 0)?, Tz::UTC, &text(args, 1)?).into()),
        "toDateInZone" => |_, args| {
            let zone = text(args, 1)?.parse().unwrap_or(Tz::UTC);
            Ok(read(&text(args, 0)?, zone, &text(args, 2)?).into())
        },
        "unixToTime" => |_, args| from_unix(&text(args, 0)?).map(Value::from),
        _ => return None,
    };
    Some(function)
}

fn time(args: &[Value], index: usize) -> Result<DateTime<FixedOffset>, String> {
    match get(args, index)? {
        Value::Time(time) => Ok(*time),
        other => other
            .to_string()
            .parse()
            .map_err(|_| format!("{:?} is not a time", other.to_string())),
    }
}

/// The time a text gives in the layout, or the start of the year 1 when it does not fit it.
fn read(written: &str, zone: Tz, value: &str) -> DateTime<FixedOffset> {
    let format = layout(written);
    let date = || NaiveDate::parse_from_str(value, &format).ok();
    let local = NaiveDateTime::parse_from_str(value, &format)
        .ok()
        .or_else(|| date()?.and_hms_opt(0, 0, 0));
    let time = local.and_then(|local| zone.from_local_datetime(&local).earliest());
    time.map_or_else(
        || DateTime::UNIX_EPOCH.fixed_offset() - chrono::TimeDelta::days(719_162),
        |time| time.fixed_offset(),
    )
}

fn from_unix(digits: &str) -> Result<DateTime<Utc>, String> {
    let number: i64 = digits
        .parse()
        .map_err(|_| format!("{digits:?} is not a number"))?;
    match digits.len() {
        10 => DateTime::from_timestamp(number, 0),
        13 => DateTime::from_timestamp_millis(number),
        16 => DateTime::from_timestamp_micros(number),
        19 => Some(DateTime::from_timestamp_nanos(number)),
        _ => None,
    }
    .ok_or_else(|| {
        format!(
            "{digits:?} is not a timestamp in seconds, milliseconds, microseconds or nanoseconds"
        )
    })
}

fn layout(written: &str) -> String {
    static PARTS: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"January|Monday|2006|Z07:00|-07:00|-0700|Jan|Mon|01|02|03|04|05|06|15|PM|MST|%")
            .unwrap()
    });
    let formatted = PARTS.replace_all(written, |part: &Captures| match &part[0] {
        "2006" => "%Y",
        "06" => "%y",
        "January" => "%B",
        "Jan" => "%b",
        "01" => "%m",
        "Monday" => "%A",
        "Mon" => "%a",
        "02" => "%d",
        "15" => "%H",
        "03" => "%I",
        "04" => "%M",
        "05" => "%S",
        "PM" => "%p",
        "MST" => "%Z",
        "Z07:00" | "-07:00" => "%:z",
        "-0700" => "%z",
        _ => "%%",
    });
    formatted.into_owned()
}
