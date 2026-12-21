//! Go's `time.Parse(time.RFC3339, s)` and its error texts, as src/gobind.rs reproduces them.
use chrono::{DateTime, Utc};

type Checked<T> = std::result::Result<T, String>;
fn quote(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        if !(' '..'\u{80}').contains(&c) {
            for b in c.encode_utf8(&mut [0; 4]).bytes() {
                out += &format!("\\x{b:02x}")
            }
        } else {
            if c == '"' || c == '\\' {
                out.push('\\')
            }
            out.push(c)
        }
    }
    out + "\""
}
pub fn parse(s: &str) -> Checked<DateTime<Utc>> {
    let b = s.as_bytes();
    let bad = |at: usize, part: &str| {
        format!(
            "parsing time {} as \"2006-01-02T15:04:05Z07:00\": cannot parse {} as {}",
            quote(s),
            quote(&s[at..]),
            quote(part)
        )
    };
    let range = |what: &str| format!("parsing time {}: {what} out of range", quote(s));
    let digit = |i: usize| b.get(i).is_some_and(u8::is_ascii_digit);
    let number = |at: usize, fixed: bool, part: &str| {
        if !digit(at) || (fixed && !digit(at + 1)) {
            return Err(bad(at, part));
        }
        let first = (b[at] - b'0') as u32;
        Ok(if digit(at + 1) {
            (first * 10 + (b[at + 1] - b'0') as u32, at + 2)
        } else {
            (first, at + 1)
        })
    };
    let skip = |at: usize, c: u8| {
        if b.get(at) == Some(&c) {
            Ok(at + 1)
        } else {
            Err(bad(at, &(c as char).to_string()))
        }
    };
    if b.len() < 4 || !b[..4].iter().all(u8::is_ascii_digit) {
        return Err(bad(0, "2006"));
    }
    let year: i32 = s[..4].parse().unwrap_or_default();
    let (month, at) = number(skip(4, b'-')?, true, "01")?;
    if !(1..=12).contains(&month) {
        return Err(range("month"));
    }
    let (day, at) = number(skip(at, b'-')?, true, "02")?;
    let (hour, at) = number(skip(at, b'T')?, false, "15")?;
    if hour >= 24 {
        return Err(range("hour"));
    }
    let (minute, at) = number(skip(at, b':')?, true, "04")?;
    if minute >= 60 {
        return Err(range("minute"));
    }
    let (second, mut at) = number(skip(at, b':')?, true, "05")?;
    if second >= 60 {
        return Err(range("second"));
    }
    let mut nanos = 0;
    if matches!(b.get(at), Some(b'.' | b',')) && digit(at + 1) {
        let start = at + 1;
        at = start;
        while digit(at) {
            at += 1
        }
        nanos = format!("{:0<9}", &s[start..at.min(start + 9)])
            .parse()
            .unwrap_or_default();
    }
    let mut offset = 0;
    if b.get(at) == Some(&b'Z') {
        at += 1
    } else {
        if b.len() < at + 6 || b[at + 3] != b':' {
            return Err(bad(at, "Z07:00"));
        }
        let (hours, _) = number(at + 1, true, "").map_err(|_| bad(at, "Z07:00"))?;
        let (minutes, _) = number(at + 4, true, "").map_err(|_| bad(at, "Z07:00"))?;
        if hours > 24 {
            return Err(range("time zone offset hour"));
        }
        if minutes > 60 {
            return Err(range("time zone offset minute"));
        }
        offset = (hours * 60 + minutes) as i64 * 60;
        match b[at] {
            b'+' => {}
            b'-' => offset = -offset,
            _ => return Err(bad(at, "Z07:00")),
        }
        at += 6
    }
    if at < b.len() {
        return Err(format!(
            "parsing time {}: extra text: {}",
            quote(s),
            quote(&s[at..])
        ));
    }
    chrono::NaiveDate::from_ymd_opt(year, month, day)
        .and_then(|d| d.and_hms_nano_opt(hour, minute, second, nanos))
        .and_then(|t| t.checked_sub_signed(chrono::Duration::seconds(offset)))
        .map(|t| t.and_utc())
        .ok_or_else(|| range("day"))
}
