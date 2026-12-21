use super::*;

// Go's Request.ParseForm: the body's pairs come before the query string's, the first
// value of a key is the one read, and a malformed body is reported before a malformed
// query string.
pub struct Form(Vec<(String, String)>);

impl Form {
    pub fn read(c: &Call) -> std::result::Result<Self, String> {
        let mut pairs = vec![];
        let mut failed = None;
        if c.method == "POST" && c.form {
            failed = pairs_of(&c.body, &mut pairs);
        }
        let query = pairs_of(c.raw.as_bytes(), &mut pairs);
        match failed.or(query) {
            Some(e) => Err(e),
            None => Ok(Self(pairs)),
        }
    }
    pub fn get(&self, key: &str) -> &str {
        self.0
            .iter()
            .find(|(k, _)| k == key)
            .map_or("", |(_, v)| v.as_str())
    }
    pub fn all(&self, key: &str) -> Vec<String> {
        let found = self.0.iter().filter(|(k, _)| k == key);
        found.map(|(_, v)| v.clone()).collect()
    }
}

fn pairs_of(raw: &[u8], out: &mut Vec<(String, String)>) -> Option<String> {
    let mut failed = None;
    for part in raw.split(|b| *b == b'&') {
        if part.contains(&b';') {
            failed = Some("invalid semicolon separator in query".to_owned());
            continue;
        }
        if part.is_empty() {
            continue;
        }
        let cut = part.iter().position(|b| *b == b'=');
        let (key, value) = cut.map_or((part, &[][..]), |i| (&part[..i], &part[i + 1..]));
        match (unescape(key), unescape(value)) {
            (Ok(key), Ok(value)) => out.push((key, value)),
            (Err(e), _) | (_, Err(e)) => {
                failed.get_or_insert(e);
            }
        }
    }
    failed
}

fn unescape(s: &[u8]) -> std::result::Result<String, String> {
    let hex = |b: u8| (b as char).to_digit(16).map(|d| d as u8);
    let mut out = Vec::with_capacity(s.len());
    let mut i = 0;
    while i < s.len() {
        match s[i] {
            b'%' => {
                let pair = s
                    .get(i + 1)
                    .copied()
                    .and_then(hex)
                    .zip(s.get(i + 2).copied().and_then(hex));
                let Some((high, low)) = pair else {
                    let shown = &s[i..s.len().min(i + 3)];
                    return Err(format!("invalid URL escape {}", quote(shown)));
                };
                out.push(high << 4 | low);
                i += 3;
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    Ok(String::from_utf8_lossy(&out).into_owned())
}

fn printable(c: char) -> bool {
    let n = c as u32;
    !(c.is_control()
        || c.is_whitespace() && c != ' '
        || matches!(
            n,
            0xad | 0x600..=0x605
                | 0x61c
                | 0x6dd
                | 0x70f
                | 0x180e
                | 0x200b..=0x200f
                | 0x202a..=0x202e
                | 0x2060..=0x2064
                | 0x2066..=0x206f
                | 0xe000..=0xf8ff
                | 0xfeff
                | 0xfff9..=0xfffb
                | 0xfffe
                | 0xffff
        )
        || n >= 0xf0000)
}

fn escape(out: &mut String, c: char, delimiter: char) {
    use std::fmt::Write;
    match c {
        '\\' => out.push_str("\\\\"),
        c if c == delimiter => {
            out.push('\\');
            out.push(c)
        }
        '\x07' => out.push_str("\\a"),
        '\x08' => out.push_str("\\b"),
        '\x0c' => out.push_str("\\f"),
        '\n' => out.push_str("\\n"),
        '\r' => out.push_str("\\r"),
        '\t' => out.push_str("\\t"),
        '\x0b' => out.push_str("\\v"),
        c if printable(c) => out.push(c),
        c if (c as u32) < 0x20 || c as u32 == 0x7f => write!(out, "\\x{:02x}", c as u32).unwrap(),
        c if (c as u32) < 0x10000 => write!(out, "\\u{:04x}", c as u32).unwrap(),
        c => write!(out, "\\U{:08x}", c as u32).unwrap(),
    }
}

// Go's strconv.Quote, which is what %q prints.
pub fn quote(s: &[u8]) -> String {
    use std::fmt::Write;
    let mut out = String::from("\"");
    for chunk in s.utf8_chunks() {
        for c in chunk.valid().chars() {
            escape(&mut out, c, '"')
        }
        for b in chunk.invalid() {
            write!(out, "\\x{b:02x}").unwrap()
        }
    }
    out.push('"');
    out
}

pub fn quote_char(c: char) -> String {
    let mut out = String::from("'");
    escape(&mut out, c, '\'');
    out.push('\'');
    out
}

// Go's %#U.
pub fn unicode(c: char) -> String {
    if printable(c) {
        format!("U+{:04X} '{c}'", c as u32)
    } else {
        format!("U+{:04X}", c as u32)
    }
}

pub fn underscores_ok(s: &[u8]) -> bool {
    let mut s = s;
    if let [b'+' | b'-', rest @ ..] = s {
        s = rest
    }
    let mut saw = b'^';
    let mut hex = false;
    if let [b'0', b'b' | b'B' | b'o' | b'O' | b'x' | b'X', rest @ ..] = s {
        hex = s[1].eq_ignore_ascii_case(&b'x');
        saw = b'0';
        s = rest
    }
    for &b in s {
        if b.is_ascii_digit() || hex && b.is_ascii_hexdigit() {
            saw = b'0'
        } else if b == b'_' {
            if saw != b'0' {
                return false;
            }
            saw = b'_'
        } else {
            if saw == b'_' {
                return false;
            }
            saw = b'!'
        }
    }
    saw != b'_'
}

// Go's strconv.ParseFloat(s, 64), for the inputs it accepts.
pub fn float(s: &str) -> Option<f64> {
    let bytes = s.as_bytes();
    let (negative, digits) = match bytes {
        [b'-', rest @ ..] => (true, rest),
        [b'+', rest @ ..] => (false, rest),
        _ => (false, bytes),
    };
    let signed = |x: f64| if negative { -x } else { x };
    if digits.eq_ignore_ascii_case(b"inf") || digits.eq_ignore_ascii_case(b"infinity") {
        return Some(signed(f64::INFINITY));
    }
    if bytes.eq_ignore_ascii_case(b"nan") {
        return Some(f64::NAN);
    }
    let hex = matches!(digits, [b'0', b'x' | b'X', ..]);
    let body = if hex { &digits[2..] } else { digits };
    let mut i = 0;
    let (mut seen, mut dot, mut underscores) = (false, false, false);
    let (mut mantissa, mut kept, mut scale) = (0u64, 0, 0i64);
    while i < body.len() {
        let b = body[i];
        if b == b'_' {
            underscores = true
        } else if b == b'.' {
            if dot {
                break;
            }
            dot = true
        } else if b.is_ascii_digit() || hex && b.is_ascii_hexdigit() {
            seen = true;
            if hex {
                if kept < 16 {
                    mantissa = mantissa << 4 | (b as char).to_digit(16)? as u64;
                    if mantissa > 0 {
                        kept += 1
                    }
                    scale -= 4 * dot as i64
                } else if !dot {
                    scale += 4
                }
            }
        } else {
            break;
        }
        i += 1
    }
    if !seen {
        return None;
    }
    let mut exponent = 0i64;
    let marker = if hex { b'p' } else { b'e' };
    if body.get(i).is_some_and(|b| b.eq_ignore_ascii_case(&marker)) {
        i += 1;
        let minus = body.get(i) == Some(&b'-');
        if matches!(body.get(i), Some(b'+' | b'-')) {
            i += 1
        }
        if !body.get(i).is_some_and(u8::is_ascii_digit) {
            return None;
        }
        while let Some(b) = body.get(i).filter(|b| b.is_ascii_digit() || **b == b'_') {
            if *b == b'_' {
                underscores = true
            } else if exponent < 10000 {
                exponent = exponent * 10 + (b - b'0') as i64
            }
            i += 1
        }
        if minus {
            exponent = -exponent
        }
    } else if hex {
        return None;
    }
    if i != body.len() || underscores && !underscores_ok(bytes) {
        return None;
    }
    let value = if hex {
        let power = (exponent + scale).clamp(-5000, 5000) as i32;
        mantissa as f64 * 2f64.powi(power.max(-1000)) * 2f64.powi(power.min(-1000) + 1000)
    } else {
        let plain: String = s.chars().filter(|c| *c != '_').collect();
        plain.trim_start_matches(['+', '-']).parse::<f64>().ok()?
    };
    value.is_finite().then(|| signed(value))
}

fn cannot(value: &str, kind: &str) -> String {
    format!("cannot parse {} to a valid {kind}", quote(value.as_bytes()))
}

// Milliseconds since the epoch, the way the Go handlers read a time parameter.
pub fn timestamp(value: &str) -> std::result::Result<i64, String> {
    if let Some(f) = float(value) {
        if !f.is_finite() {
            return Err(cannot(value, "timestamp"));
        }
        let whole = f.trunc();
        return Ok((whole as i64)
            .saturating_mul(1000)
            .saturating_add(((f - whole) * 1e3).round() as i64));
    }
    let shape = value.contains('T') && !value.ends_with('z');
    DateTime::parse_from_rfc3339(value)
        .ok()
        .filter(|_| shape)
        .map(|t| t.timestamp_millis())
        .ok_or_else(|| cannot(value, "timestamp"))
}

// Prometheus' model.ParseDuration, in nanoseconds.
pub fn model_duration(s: &str) -> Option<i64> {
    if s == "0" {
        return Some(0);
    }
    if s.is_empty() {
        return None;
    }
    let (mut rest, mut total, mut last) = (s, 0u64, 0);
    while !rest.is_empty() {
        let digits = rest.len() - rest.trim_start_matches(|c: char| c.is_ascii_digit()).len();
        if digits == 0 {
            return None;
        }
        let n: u64 = rest[..digits].parse().ok()?;
        rest = &rest[digits..];
        let end = rest
            .find(|c: char| c.is_ascii_digit())
            .unwrap_or(rest.len());
        let (order, unit) = match &rest[..end] {
            "y" => (1, 365 * 86_400_000u64),
            "w" => (2, 7 * 86_400_000),
            "d" => (3, 86_400_000),
            "h" => (4, 3_600_000),
            "m" => (5, 60_000),
            "s" => (6, 1000),
            "ms" => (7, 1),
            _ => return None,
        };
        if order <= last {
            return None;
        }
        last = order;
        rest = &rest[end..];
        let unit = unit * 1_000_000;
        if n > (1 << 63) / unit {
            return None;
        }
        total = total
            .checked_add(n * unit)
            .filter(|t| *t <= i64::MAX as u64)?;
    }
    Some(total as i64)
}

// Nanoseconds, the way the Go handlers read a duration parameter.
pub fn duration(value: &str) -> std::result::Result<i64, String> {
    if let Some(f) = float(value) {
        let d = f * 1e9;
        if d.is_nan() || d >= i64::MAX as f64 || d <= i64::MIN as f64 {
            return Err(cannot(value, "duration") + ": it overflows int64");
        }
        return Ok(d as i64);
    }
    model_duration(value).ok_or_else(|| cannot(value, "duration"))
}

// Go's strconv.Atoi for a limit that must not be negative.
pub fn limit(raw: &str) -> Option<usize> {
    if raw.is_empty() {
        return Some(0);
    }
    let digits = raw.strip_prefix(['+', '-']).unwrap_or(raw);
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let n = digits.parse::<i64>().ok()?;
    (n == 0 || !raw.starts_with('-')).then_some(n as usize)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_numbers_like_go() {
        for (text, want) in [
            ("1_000", Some(1000.)),
            ("0x1p3", Some(8.)),
            ("0x_1p1", Some(2.)),
            ("0x1.8p1", Some(3.)),
            ("+inf", Some(f64::INFINITY)),
            ("Infinity", Some(f64::INFINITY)),
            ("1e-999", Some(0.)),
            ("1.", Some(1.)),
            (".5", Some(0.5)),
            ("+.5e1", Some(5.)),
            ("-2.5", Some(-2.5)),
            ("1__0", None),
            ("0x10", None),
            ("infi", None),
            ("1e999", None),
            (" 1", None),
            ("1 ", None),
            ("-", None),
            ("1e", None),
            ("", None),
            ("+nan", None),
        ] {
            assert_eq!(float(text), want, "{text}");
        }
        assert!(float("NaN").unwrap().is_nan());
    }

    #[test]
    fn reads_durations_like_go() {
        assert_eq!(model_duration("1h30m"), Some(5_400_000_000_000));
        assert_eq!(model_duration("5ms"), Some(5_000_000));
        assert_eq!(model_duration("1m1h"), None);
        assert_eq!(model_duration("1ns"), None);
        assert_eq!(duration("0.5"), Ok(500_000_000));
        assert_eq!(
            duration("1e400"),
            Err("cannot parse \"1e400\" to a valid duration".into())
        );
        assert_eq!(
            duration("1e300"),
            Err("cannot parse \"1e300\" to a valid duration: it overflows int64".into())
        );
    }

    #[test]
    fn quotes_like_go() {
        assert_eq!(quote(b"%zz"), "\"%zz\"");
        assert_eq!(quote(b"a\"\n\xff\x01"), "\"a\\\"\\n\\xff\\x01\"");
        assert_eq!(quote_char('\''), "'\\''");
        assert_eq!(unicode('q'), "U+0071 'q'");
        assert_eq!(unicode('\n'), "U+000A");
    }
}
