//! Functions that read the date or the time of day, in UTC, of a number of seconds since 1970.

use chrono::{DateTime, Datelike, Timelike, Utc};

pub fn function(name: &str) -> Option<fn(f64) -> f64> {
    Some(match name {
        "year" => |x| part(x, |time| time.year() as f64),
        "month" => |x| part(x, |time| time.month().into()),
        "day_of_month" => |x| part(x, |time| time.day().into()),
        "day_of_week" => |x| part(x, |time| time.weekday().num_days_from_sunday().into()),
        "day_of_year" => |x| part(x, |time| time.ordinal().into()),
        "days_in_month" => |x| part(x, |time| time.num_days_in_month().into()),
        "hour" => |x| part(x, |time| time.hour().into()),
        "minute" => |x| part(x, |time| time.minute().into()),
        _ => return None,
    })
}

fn part(seconds: f64, read: fn(DateTime<Utc>) -> f64) -> f64 {
    DateTime::from_timestamp(seconds.trunc() as i64, 0).map_or(f64::NAN, read)
}
