//! Numbers, durations and sizes as people write them in queries and in what they log.

/// A decimal number. One too large for an `f64` is none, while a written `inf` or `NaN` is.
pub fn number(text: &str) -> Option<f64> {
    let number: f64 = text.parse().ok()?;
    let spelled = !text.contains(|c: char| c.is_ascii_digit());
    (number.is_finite() || spelled).then_some(number)
}

/// A duration such as `1h30m`, `1.5s` or `-2d`, in nanoseconds. Of the numbers without a unit only
/// `0` is one.
pub fn duration(text: &str) -> Option<i64> {
    let (negative, mut rest) = match text.strip_prefix('-') {
        Some(rest) => (true, rest),
        None => (false, text.strip_prefix('+').unwrap_or(text)),
    };
    if rest == "0" {
        return Some(0);
    }
    let digit = |c: char| c.is_ascii_digit() || c == '.';
    let mut total = 0i64;
    while !rest.is_empty() {
        let (amount, after) = rest.split_at(rest.find(|c| !digit(c))?);
        let (unit, after) = after.split_at(after.find(digit).unwrap_or(after.len()));
        rest = after;
        let nanoseconds = match unit {
            "ns" => 1,
            "us" | "µs" | "μs" => 1_000,
            "ms" => 1_000_000,
            "s" => 1_000_000_000,
            "m" => 60_000_000_000,
            "h" => 3_600_000_000_000,
            "d" => 86_400_000_000_000,
            "w" => 604_800_000_000_000,
            "y" => 31_536_000_000_000_000,
            _ => return None,
        };
        let part = match amount.parse::<i64>() {
            Ok(whole) => whole.checked_mul(nanoseconds)?,
            Err(_) => {
                let part = amount.parse::<f64>().ok()? * nanoseconds as f64;
                (part < i64::MAX as f64).then_some(part.round() as i64)?
            }
        };
        total = total.checked_add(part)?;
    }
    let read = !text.is_empty() && text.ends_with(char::is_alphabetic);
    read.then_some(if negative { -total } else { total })
}

/// A size such as `1.5KiB`, `2,048 kb` or `3M`, in bytes.
pub fn bytes(text: &str) -> Option<f64> {
    let digit = |c: char| c.is_ascii_digit() || matches!(c, '.' | ',');
    let (amount, unit) = text.split_at(text.find(|c| !digit(c)).unwrap_or(text.len()));
    let unit = unit.trim().to_lowercase();
    let unit = unit.strip_suffix('b').unwrap_or(&unit);
    let (base, prefix) = match unit.strip_suffix('i') {
        Some(prefix) if !prefix.is_empty() => (1024f64, prefix),
        _ => (1000., unit),
    };
    let power = ["", "k", "m", "g", "t", "p", "e"]
        .iter()
        .position(|name| *name == prefix)?;
    let amount: f64 = amount.replace(',', "").parse().ok()?;
    Some((amount * base.powi(power as i32)).trunc())
}

/// A duration the way people read one: `721h0m0s`, `1.5ms`.
pub fn duration_text(nanoseconds: i64) -> String {
    let sign = if nanoseconds < 0 { "-" } else { "" };
    let left = nanoseconds.unsigned_abs();
    match left {
        0 => "0s".into(),
        1..1_000 => format!("{sign}{left}ns"),
        1_000..1_000_000 => format!("{sign}{}µs", left as f64 / 1e3),
        1_000_000..1_000_000_000 => format!("{sign}{}ms", left as f64 / 1e6),
        _ => {
            let (hours, minutes) = (left / 3_600_000_000_000, left / 60_000_000_000 % 60);
            let seconds = (left % 60_000_000_000) as f64 / 1e9;
            match (hours, minutes) {
                (0, 0) => format!("{sign}{seconds}s"),
                (0, _) => format!("{sign}{minutes}m{seconds}s"),
                _ => format!("{sign}{hours}h{minutes}m{seconds}s"),
            }
        }
    }
}

/// A duration the way a query writes one, in milliseconds: 90500 is `1m30s500ms`.
pub fn query_duration(milliseconds: i64) -> String {
    let mut left = milliseconds.max(1);
    let mut text = String::new();
    // Years and weeks only when nothing is left over.
    for (unit, size, whole) in [
        ("y", 365 * 86_400_000, true),
        ("w", 7 * 86_400_000, true),
        ("d", 86_400_000, false),
        ("h", 3_600_000, false),
        ("m", 60_000, false),
        ("s", 1000, false),
        ("ms", 1, false),
    ] {
        if left >= size && !(whole && left % size != 0) {
            text += &format!("{}{unit}", left / size);
            left %= size;
        }
    }
    text
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn numbers() {
        assert_eq!(number("1.5"), Some(1.5));
        assert_eq!(number("+Inf"), Some(f64::INFINITY));
        assert!(number("NaN").is_some_and(f64::is_nan));
        for refused in ["1e400", "-1e309", "1_0", "0x10", "", " 1"] {
            assert_eq!(number(refused), None, "{refused}");
        }
    }

    #[test]
    fn durations() {
        const SECOND: i64 = 1_000_000_000;
        for (text, read) in [
            ("1h30m", 5400 * SECOND),
            ("1.5s", 3 * SECOND / 2),
            ("-1.5s", -3 * SECOND / 2),
            ("1d", 86_400 * SECOND),
            ("5ms", 5_000_000),
            ("0", 0),
        ] {
            assert_eq!(duration(text), Some(read), "{text}");
        }
        for refused in ["", "-", "90", "5", "1x", "m", "1.2.3s", "293y", "s5m"] {
            assert_eq!(duration(refused), None, "{refused}");
        }
    }

    #[test]
    fn sizes() {
        assert_eq!(bytes("1.5KiB"), Some(1536.));
        assert_eq!(bytes("2,048 kb"), Some(2_048_000.));
        assert_eq!(bytes("3M"), Some(3e6));
        assert_eq!(bytes("12"), Some(12.));
        for refused in ["5 XB", "", "kb", "i"] {
            assert_eq!(bytes(refused), None, "{refused}");
        }
    }

    #[test]
    fn written_durations() {
        const HOUR: i64 = 3_600_000_000_000;
        assert_eq!(duration_text(721 * HOUR), "721h0m0s");
        assert_eq!(duration_text(744 * HOUR + 1_500_000_000), "744h0m1.5s");
        assert_eq!(duration_text(90_000_000_000), "1m30s");
        assert_eq!(duration_text(-1_500_000), "-1.5ms");
        assert_eq!(duration_text(0), "0s");
        assert_eq!(query_duration(90_500), "1m30s500ms");
        assert_eq!(query_duration(0), "1ms");
        assert_eq!(query_duration(7 * 86_400_000), "1w");
        assert_eq!(query_duration(8 * 86_400_000), "8d");
        assert_eq!(query_duration(365 * 86_400_000), "1y");
    }
}
