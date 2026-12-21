//! YAML written the way gopkg.in/yaml.v3 (indent 2, unlimited width) writes a value that Go decoded from
//! JSON into `any`: numbers are float64, map keys sorted by yaml.v3's key order, strings quoted only when a
//! plain scalar would read back as something else.
use serde_json::Value;

pub fn to_string(value: &Value) -> String {
    let mut e = Emitter {
        out: String::new(),
        column: 0,
        whitespace: true,
        indention: true,
        indent: -1,
        indents: vec![],
    };
    e.node(value, Ctx::default());
    e.write_indent();
    e.out
}

#[derive(Clone, Copy, Default)]
struct Ctx {
    simple_key: bool,
    seq_item: bool,
}

#[derive(Clone, Copy, PartialEq)]
enum Style {
    Plain,
    Single,
    Double,
    Literal,
}

struct Emitter {
    out: String,
    column: usize,
    whitespace: bool,
    indention: bool,
    indent: i64,
    indents: Vec<i64>,
}

fn is_break(c: char) -> bool {
    matches!(c, '\r' | '\n' | '\u{85}' | '\u{2028}' | '\u{2029}')
}
fn is_blank(c: Option<char>) -> bool {
    matches!(c, None | Some(' ' | '\t'))
}
fn printable(c: char) -> bool {
    let c = c as u32;
    c == 0x0A
        || (0x20..=0x7E).contains(&c)
        || (0xA0..=0xD7FF).contains(&c)
        || ((0xE000..=0xFFFD).contains(&c) && c != 0xFEFF)
}

struct Analysis {
    multiline: bool,
    block_plain: bool,
    single_quoted: bool,
    block: bool,
}

fn analyze(value: &str) -> Analysis {
    if value.is_empty() {
        return Analysis {
            multiline: false,
            block_plain: true,
            single_quoted: true,
            block: false,
        };
    }
    let chars: Vec<char> = value.chars().collect();
    let mut block_indicators = value.starts_with("---") || value.starts_with("...");
    let (mut line_breaks, mut special, mut tabs) = (false, false, false);
    let (mut leading_space, mut leading_break, mut trailing_space, mut trailing_break) =
        (false, false, false, false);
    let (mut break_space, mut space_break) = (false, false);
    let (mut previous_space, mut previous_break) = (false, false);
    let mut preceded_by_whitespace = true;
    for (i, &c) in chars.iter().enumerate() {
        let followed_by_whitespace = is_blank(chars.get(i + 1).copied());
        if i == 0 {
            match c {
                '#' | ',' | '[' | ']' | '{' | '}' | '&' | '*' | '!' | '|' | '>' | '\'' | '"'
                | '%' | '@' | '`' => block_indicators = true,
                '?' | ':' | '-' if followed_by_whitespace => block_indicators = true,
                _ => {}
            }
        } else if (c == ':' && followed_by_whitespace) || (c == '#' && preceded_by_whitespace) {
            block_indicators = true;
        }
        if c == '\t' {
            tabs = true;
        } else if !printable(c) {
            special = true;
        }
        let last = i + 1 == chars.len();
        if c == ' ' {
            leading_space |= i == 0;
            trailing_space |= last;
            break_space |= previous_break;
            (previous_space, previous_break) = (true, false);
        } else if is_break(c) {
            line_breaks = true;
            leading_break |= i == 0;
            trailing_break |= last;
            space_break |= previous_space;
            (previous_space, previous_break) = (false, true);
        } else {
            (previous_space, previous_break) = (false, false);
        }
        preceded_by_whitespace = c == ' ' || c == '\t' || is_break(c) || c == '\0';
    }
    let mut a = Analysis {
        multiline: line_breaks,
        block_plain: true,
        single_quoted: true,
        block: true,
    };
    if leading_space || leading_break || trailing_space || trailing_break {
        a.block_plain = false;
    }
    if trailing_space {
        a.block = false;
    }
    if break_space || space_break || tabs || special {
        a.block_plain = false;
        a.single_quoted = false;
    }
    if space_break || special {
        a.block = false;
    }
    if line_breaks || block_indicators {
        a.block_plain = false;
    }
    a
}

/// Whether yaml.v3 reads `s` back as a string when it is written unquoted.
fn plain_string(s: &str) -> bool {
    if matches!(
        s,
        "y" | "Y"
            | "yes"
            | "Yes"
            | "YES"
            | "on"
            | "On"
            | "ON"
            | "n"
            | "N"
            | "no"
            | "No"
            | "NO"
            | "off"
            | "Off"
            | "OFF"
    ) {
        return false;
    }
    if matches!(
        s,
        "true"
            | "True"
            | "TRUE"
            | "false"
            | "False"
            | "FALSE"
            | ""
            | "~"
            | "null"
            | "Null"
            | "NULL"
            | ".nan"
            | ".NaN"
            | ".NAN"
            | ".inf"
            | ".Inf"
            | ".INF"
            | "+.inf"
            | "+.Inf"
            | "+.INF"
            | "-.inf"
            | "-.Inf"
            | "-.INF"
    ) {
        return false;
    }
    let first = s.as_bytes()[0];
    match first {
        b'.' => !go_float(s),
        b'+' | b'-' | b'0'..=b'9' => {
            if base60(s) || timestamp(s) {
                return false;
            }
            let plain = s.replace('_', "");
            !(go_int(&plain) || (float_syntax(&plain) && go_float(&plain)))
        }
        _ => true,
    }
}

fn base60(s: &str) -> bool {
    if !s.contains(':') {
        return false;
    }
    let body = s.strip_prefix(['+', '-']).unwrap_or(s);
    let (whole, fraction) = body.split_once('.').unwrap_or((body, ""));
    if !fraction.bytes().all(|b| b.is_ascii_digit() || b == b'_') {
        return false;
    }
    let mut parts = whole.split(':');
    let head = parts.next().unwrap_or_default();
    if !head.starts_with(|c: char| c.is_ascii_digit())
        || !head.bytes().all(|b| b.is_ascii_digit() || b == b'_')
    {
        return false;
    }
    parts.all(|p| {
        let b = p.as_bytes();
        match b.len() {
            1 => b[0].is_ascii_digit(),
            2 => (b'0'..=b'5').contains(&b[0]) && b[1].is_ascii_digit(),
            _ => false,
        }
    })
}

fn digits(s: &str, radix: u32) -> bool {
    !s.is_empty() && s.chars().all(|c| c.is_digit(radix))
}

fn go_int(s: &str) -> bool {
    let body = s.strip_prefix(['+', '-']).unwrap_or(s);
    let negative = s.starts_with('-');
    let (radix, rest) = if let Some(r) = body.strip_prefix("0x").or(body.strip_prefix("0X")) {
        (16, r)
    } else if let Some(r) = body.strip_prefix("0b").or(body.strip_prefix("0B")) {
        (2, r)
    } else if let Some(r) = body.strip_prefix("0o").or(body.strip_prefix("0O")) {
        (8, r)
    } else if body.len() > 1 && body.starts_with('0') {
        (8, &body[1..])
    } else {
        (10, body)
    };
    if !digits(rest, radix) {
        return false;
    }
    match u128::from_str_radix(rest, radix) {
        Ok(v) if negative => v <= 1 << 63,
        Ok(v) => v <= u64::MAX as u128,
        Err(_) => false,
    }
}

fn float_syntax(s: &str) -> bool {
    let body = s.strip_prefix(['+', '-']).unwrap_or(s);
    let (mantissa, exponent) = match body.find(['e', 'E']) {
        Some(i) => (&body[..i], Some(&body[i + 1..])),
        None => (body, None),
    };
    let mantissa_ok = match mantissa.split_once('.') {
        Some(("", fraction)) => digits(fraction, 10),
        Some((whole, fraction)) => {
            digits(whole, 10) && fraction.bytes().all(|b| b.is_ascii_digit())
        }
        None => digits(mantissa, 10),
    };
    mantissa_ok && exponent.is_none_or(|e| digits(e.strip_prefix(['+', '-']).unwrap_or(e), 10))
}

// strconv.ParseFloat succeeds: decimal syntax (or inf/nan) whose value does not overflow.
fn go_float(s: &str) -> bool {
    let body = s.strip_prefix(['+', '-']).unwrap_or(s).to_ascii_lowercase();
    if matches!(body.as_str(), "inf" | "infinity" | "nan") {
        return true;
    }
    float_syntax(s) && s.parse::<f64>().is_ok_and(f64::is_finite)
}

fn number(n: &str, len: usize) -> Option<u32> {
    (n.len() <= len && !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()))
        .then(|| n.parse().ok())
        .flatten()
}

// time.Parse with yaml.v3's timestamp layouts.
fn timestamp(s: &str) -> bool {
    let b = s.as_bytes();
    if b.len() < 5 || !b[..4].iter().all(u8::is_ascii_digit) || b[4] != b'-' {
        return false;
    }
    let date = |d: &str| -> bool {
        let mut it = d.split('-');
        let (Some(y), Some(m), Some(day), None) = (it.next(), it.next(), it.next(), it.next())
        else {
            return false;
        };
        let (Some(y), Some(m), Some(day)) = (number(y, 4), number(m, 2), number(day, 2)) else {
            return false;
        };
        chrono::NaiveDate::from_ymd_opt(y as i32, m, day).is_some()
    };
    let clock = |t: &str| -> bool {
        let (t, fraction) = match t.split_once('.') {
            Some((a, f)) => (a, Some(f)),
            None => (t, None),
        };
        if fraction.is_some_and(|f| !digits(f, 10)) {
            return false;
        }
        let mut it = t.split(':');
        let (Some(h), Some(m), Some(sec), None) = (it.next(), it.next(), it.next(), it.next())
        else {
            return false;
        };
        matches!((number(h, 2), number(m, 2), number(sec, 2)), (Some(h), Some(m), Some(sec)) if h < 24 && m < 60 && sec < 60)
    };
    let zone = |z: &str| -> bool {
        if z == "Z" {
            return true;
        }
        let b = z.as_bytes();
        b.len() == 6
            && matches!(b[0], b'+' | b'-')
            && b[3] == b':'
            && matches!((number(&z[1..3], 2), number(&z[4..6], 2)), (Some(h), Some(m)) if h < 24 && m < 60)
    };
    if date(s) {
        return true;
    }
    if let Some((d, rest)) = s.split_once(['T', 't']) {
        let split = rest.rfind(['Z', '+', '-']);
        if let Some(i) = split
            && date(d)
            && clock(&rest[..i])
            && zone(&rest[i..])
        {
            return true;
        }
    }
    if let Some((d, rest)) = s.split_once(' ') {
        return date(d) && clock(rest);
    }
    false
}

/// strconv.FormatFloat(f, 'g', -1, 64).
pub fn go_float_text(f: f64) -> String {
    if f == 0. {
        return if f.is_sign_negative() { "-0" } else { "0" }.into();
    }
    let sci = format!("{:e}", f.abs());
    let (mantissa, exp) = sci.split_once('e').unwrap_or((&sci, "0"));
    let exp: i32 = exp.parse().unwrap_or(0);
    let digits: String = mantissa.chars().filter(char::is_ascii_digit).collect();
    let sign = if f < 0. { "-" } else { "" };
    if !(-4..6).contains(&exp) {
        let rest = if digits.len() > 1 {
            format!(".{}", &digits[1..])
        } else {
            String::new()
        };
        let e_sign = if exp < 0 { '-' } else { '+' };
        return format!("{sign}{}{rest}e{e_sign}{:02}", &digits[..1], exp.abs());
    }
    let point = exp + 1;
    let text = if point <= 0 {
        format!("0.{}{}", "0".repeat((-point) as usize), digits)
    } else if point as usize >= digits.len() {
        format!("{}{}", digits, "0".repeat(point as usize - digits.len()))
    } else {
        format!(
            "{}.{}",
            &digits[..point as usize],
            &digits[point as usize..]
        )
    };
    format!("{sign}{text}")
}

impl Emitter {
    fn put(&mut self, c: char) {
        self.out.push(c);
        self.column += 1;
    }
    fn put_break(&mut self) {
        self.out.push('\n');
        self.column = 0;
        self.indention = true;
    }
    fn write_break(&mut self, c: char) {
        if c == '\n' {
            self.put_break();
        } else {
            self.put(c);
            self.column = 0;
            self.indention = true;
        }
    }
    fn write_indent(&mut self) {
        let indent = self.indent.max(0) as usize;
        if !self.indention || self.column > indent || (self.column == indent && !self.whitespace) {
            self.put_break();
        }
        while self.column < indent {
            self.put(' ');
        }
        self.whitespace = true;
    }
    fn indicator(
        &mut self,
        text: &str,
        need_whitespace: bool,
        is_whitespace: bool,
        is_indention: bool,
    ) {
        if need_whitespace && !self.whitespace {
            self.put(' ');
        }
        for c in text.chars() {
            self.put(c);
        }
        self.whitespace = is_whitespace;
        self.indention = self.indention && is_indention;
    }
    fn increase_indent(&mut self, flow: bool, seq_item: bool) {
        self.indents.push(self.indent);
        if self.indent < 0 {
            self.indent = if flow { 2 } else { 0 };
        } else if seq_item {
            self.indent += 2;
        } else {
            self.indent = 2 * ((self.indent + 2) / 2);
        }
    }
    fn pop_indent(&mut self) {
        self.indent = self.indents.pop().unwrap_or(-1);
    }
    fn node(&mut self, value: &Value, ctx: Ctx) {
        match value {
            Value::Null => self.scalar("null", Style::Plain, ctx),
            Value::Bool(b) => self.scalar(if *b { "true" } else { "false" }, Style::Plain, ctx),
            Value::Number(n) => {
                let text = go_float_text(n.as_f64().unwrap_or(0.));
                self.scalar(&text, Style::Plain, ctx)
            }
            Value::String(s) => {
                let style = if s.contains('\n') {
                    Style::Literal
                } else if plain_string(s) && !s.is_empty() {
                    Style::Plain
                } else {
                    Style::Double
                };
                self.scalar(s, style, ctx)
            }
            Value::Array(items) if items.is_empty() => self.empty("[", "]", ctx),
            Value::Object(map) if map.is_empty() => self.empty("{", "}", ctx),
            Value::Array(items) => {
                self.increase_indent(false, ctx.seq_item);
                for item in items {
                    self.write_indent();
                    self.indicator("-", true, false, true);
                    self.node(
                        item,
                        Ctx {
                            simple_key: false,
                            seq_item: true,
                        },
                    );
                }
                self.pop_indent();
            }
            Value::Object(map) => {
                self.increase_indent(false, ctx.seq_item);
                for (key, item) in map {
                    self.write_indent();
                    let key_value = Value::String(key.clone());
                    if !analyze(key).multiline && key.len() <= 128 {
                        self.node(
                            &key_value,
                            Ctx {
                                simple_key: true,
                                seq_item: false,
                            },
                        );
                        self.indicator(":", false, false, false);
                    } else {
                        self.indicator("?", true, false, true);
                        self.node(&key_value, Ctx::default());
                        self.write_indent();
                        self.indicator(":", true, false, true);
                    }
                    self.node(item, Ctx::default());
                }
                self.pop_indent();
            }
        }
    }
    fn empty(&mut self, open: &str, close: &str, ctx: Ctx) {
        self.indicator(open, true, true, false);
        self.increase_indent(true, ctx.seq_item);
        self.pop_indent();
        if self.column == 0 {
            self.write_indent();
        }
        self.indicator(close, false, false, false);
    }
    fn scalar(&mut self, value: &str, style: Style, ctx: Ctx) {
        let a = analyze(value);
        let mut style = style;
        if ctx.simple_key && a.multiline {
            style = Style::Double;
        }
        if style == Style::Plain && (!a.block_plain || (value.is_empty() && ctx.simple_key)) {
            style = Style::Single;
        }
        if style == Style::Single && !a.single_quoted {
            style = Style::Double;
        }
        if style == Style::Literal && (!a.block || ctx.simple_key) {
            style = Style::Double;
        }
        self.increase_indent(true, ctx.seq_item);
        match style {
            Style::Plain => self.plain(value),
            Style::Single => self.single(value),
            Style::Double => self.double(value),
            Style::Literal => self.literal(value),
        }
        self.pop_indent();
    }
    fn plain(&mut self, value: &str) {
        if !value.is_empty() && !self.whitespace {
            self.put(' ');
        }
        for c in value.chars() {
            self.put(c);
        }
        if !value.is_empty() {
            self.whitespace = false;
        }
        self.indention = false;
    }
    fn single(&mut self, value: &str) {
        self.indicator("'", true, false, false);
        let mut breaks = false;
        for c in value.chars() {
            if is_break(c) {
                if !breaks && c == '\n' {
                    self.put_break();
                }
                self.write_break(c);
                breaks = true;
            } else {
                if breaks {
                    self.write_indent();
                }
                if c == '\'' {
                    self.put('\'');
                }
                self.put(c);
                if c != ' ' {
                    self.indention = false;
                }
                breaks = false;
            }
        }
        self.indicator("'", false, false, false);
        self.whitespace = false;
        self.indention = false;
    }
    fn double(&mut self, value: &str) {
        self.indicator("\"", true, false, false);
        let bom = value.starts_with('\u{feff}');
        for c in value.chars() {
            if bom || !printable(c) || is_break(c) || c == '"' || c == '\\' {
                self.put('\\');
                let v = c as u32;
                let short = match v {
                    0x00 => Some('0'),
                    0x07 => Some('a'),
                    0x08 => Some('b'),
                    0x09 => Some('t'),
                    0x0A => Some('n'),
                    0x0B => Some('v'),
                    0x0C => Some('f'),
                    0x0D => Some('r'),
                    0x1B => Some('e'),
                    0x22 => Some('"'),
                    0x5C => Some('\\'),
                    0x85 => Some('N'),
                    0xA0 => Some('_'),
                    0x2028 => Some('L'),
                    0x2029 => Some('P'),
                    _ => None,
                };
                if let Some(s) = short {
                    self.put(s);
                } else {
                    let text = if v <= 0xFF {
                        format!("x{v:02X}")
                    } else if v <= 0xFFFF {
                        format!("u{v:04X}")
                    } else {
                        format!("U{v:08X}")
                    };
                    for c in text.chars() {
                        self.put(c);
                    }
                }
            } else {
                self.put(c);
            }
        }
        self.indicator("\"", false, false, false);
        self.whitespace = false;
        self.indention = false;
    }
    fn literal(&mut self, value: &str) {
        self.indicator("|", true, false, false);
        let chars: Vec<char> = value.chars().collect();
        if chars.first().is_some_and(|&c| c == ' ' || is_break(c)) {
            self.indicator("2", false, false, false);
        }
        let chomp = match chars.as_slice() {
            [] => Some("-"),
            [.., last] if !is_break(*last) => Some("-"),
            [_] => Some("+"),
            [.., before, _] if is_break(*before) => Some("+"),
            _ => None,
        };
        if let Some(hint) = chomp {
            self.indicator(hint, false, false, false);
        }
        self.whitespace = true;
        let mut breaks = true;
        for c in chars {
            if is_break(c) {
                self.write_break(c);
                breaks = true;
            } else {
                if breaks {
                    self.write_indent();
                }
                self.put(c);
                self.indention = false;
                breaks = false;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn writes_like_yaml_v3() {
        // Expected texts come from gopkg.in/yaml.v3 v3.0.1 encoding Go's json.Unmarshal of the input.
        for (input, want) in [
            (r##"{"v": "1_000"}"##, r##""v: \"1_000\"\n""##),
            (r##"{"v": "2026-12-21"}"##, r##""v: \"2026-12-21\"\n""##),
            (r##"{"v": "a #b"}"##, r##""v: 'a #b'\n""##),
            (r##"{"v": "a\nb"}"##, r##""v: |-\n  a\n  b\n""##),
            (r##"{"v": " a\nb"}"##, r##""v: |2-\n   a\n  b\n""##),
            (r##"{"v": "a \nb"}"##, r##""v: \"a \\nb\"\n""##),
            (
                r##"{"v": "x\ud83d\ude00"}"##,
                r##""v: \"x\\U0001F600\"\n""##,
            ),
            (
                r##"{"v": "\ufeffabc"}"##,
                r##""v: \"\\uFEFF\\x61\\x62\\x63\"\n""##,
            ),
            (r##"{"v": "<<"}"##, r##""v: <<\n""##),
            (
                r##"{"v": "line1\nline2\n\n"}"##,
                r##""v: |+\n  line1\n  line2\n\n""##,
            ),
            (r##"{"n": 0}"##, r##""\"n\": 0\n""##),
            (r##"{"n": -0.0}"##, r##""\"n\": -0\n""##),
            (r##"{"n": 50000000}"##, r##""\"n\": 5e+07\n""##),
            (r##"{"n": 1234567}"##, r##""\"n\": 1.234567e+06\n""##),
            (r##"{"n": 1e-07}"##, r##""\"n\": 1e-07\n""##),
            (
                r##"{"1:20:30": ["- a", [[1e-07, "x\ud83d\ude00"], "<<", "0"]], "2026-12-21T17:07:04.123456789Z": {}, "1e400": [[["? a"]], "1."]}"##,
                r##""1e400:\n  - - - '? a'\n  - \"1.\"\n\"1:20:30\":\n  - '- a'\n  - - - 1e-07\n      - \"x\\U0001F600\"\n    - <<\n    - \"0\"\n\"2026-12-21T17:07:04.123456789Z\": {}\n""##,
            ),
            (
                r##"[[{"-": {"": -0.0, "2026-12-21x": "2026-12-21", "+": "~"}}, {"2026-02-30": "a: b", "2026-12-21T17:07:04Z": ["<<", "\u2028x"]}], "+1", []]"##,
                r##""- - '-':\n      \"\": -0\n      +: \"~\"\n      2026-12-21x: \"2026-12-21\"\n  - 2026-02-30: 'a: b'\n    \"2026-12-21T17:07:04Z\":\n      - <<\n      - '\u2028        x'\n- \"+1\"\n- []\n""##,
            ),
            (
                r##"{".e5": [100, [["-inf"], ["'q'", "00"]]], "2026-12-21t17:07:04+02:00": "`a", ".": {"_1": {}, "n": {}, "+1": "<<"}}"##,
                r##"".:\n  \"+1\": <<\n  _1: {}\n  \"n\": {}\n.e5:\n  - 100\n  - - - -inf\n    - - '''q'''\n      - \"00\"\n\"2026-12-21t17:07:04+02:00\": '`a'\n""##,
            ),
            (
                r##"{"a": [], "b": {}, "c": [[]], "d": [{}], "e": [[1, [2, {"x": [3]}]], {"y": {"z": []}}], "f": null, "g": true}"##,
                r##""a: []\nb: {}\nc:\n  - []\nd:\n  - {}\ne:\n  - - 1\n    - - 2\n      - x:\n          - 3\n  - \"y\":\n      z: []\nf: null\ng: true\n""##,
            ),
            (
                r##"[[{"a": 1, "b": [1, 2]}, "s"], ["multi\nline", {"m": "x\ny\n"}]]"##,
                r##""- - a: 1\n    b:\n      - 1\n      - 2\n  - s\n- - |-\n    multi\n    line\n  - m: |\n      x\n      y\n""##,
            ),
            (
                r##"{"kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk": 1, "kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk": 2, "multi\nkey": 3, "": 4}"##,
                r##""\"\": 4\nkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk: 2\n? kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk\n: 1\n? |-\n  multi\n  key\n: 3\n""##,
            ),
        ] {
            let value = crate::gotypes::yaml_sorted(serde_json::from_str(input).unwrap());
            let want: String = serde_json::from_str(want).unwrap();
            assert_eq!(to_string(&value), want, "{input}");
        }
        assert_eq!(go_float_text(123456.), "123456");
        assert_eq!(go_float_text(1234567.), "1.234567e+06");
        assert_eq!(go_float_text(0.0001), "0.0001");
        assert_eq!(go_float_text(0.00001), "1e-05");
        assert_eq!(go_float_text(-2.5), "-2.5");
    }
}
