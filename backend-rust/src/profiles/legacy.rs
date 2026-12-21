//! pprof's parseLegacy: the CPU profilez binary, heapz, growthz, fragmentationz, Go count,
//! threadz, contention and Java formats.

use super::parse::{Function, Location, ProfSample, Profile};
use crate::query::params::{quote, underscores_ok};
use regex::bytes::Regex;
use std::collections::HashMap;
use std::sync::LazyLock;

const UNRECOGNIZED: &str = "unrecognized profile format";
const MALFORMED: &str = "malformed profile format";
const TOO_LONG: &str = "bufio.Scanner: token too long";

fn re(pattern: &str) -> Regex {
    Regex::new(&format!("(?-u){pattern}")).unwrap()
}

macro_rules! regexes {
    ($($name:ident = $pattern:expr;)*) => {
        $(static $name: LazyLock<Regex> = LazyLock::new(|| re($pattern));)*
    };
}

regexes! {
    COUNT_START = r"\A([^\t\n\f\r ]+) profile: total [0-9]+\z";
    COUNT = r"\A([0-9]+) @(( 0x[0-9a-f]+)+)\z";
    HEAP_HEADER = r"heap profile: *([0-9]+): *([0-9]+) *\[ *([0-9]+): *([0-9]+) *\] *@ *(heap[_a-z0-9]*)/?([0-9]*)";
    HEAP_SAMPLE = r"(-?[0-9]+): *(-?[0-9]+) *\[ *([0-9]+): *([0-9]+) *] @([ x0-9a-f]*)";
    CONTENTION_SAMPLE = r"([0-9]+) *([0-9]+) @([ x0-9a-f]*)";
    HEX_NUMBER = r"0x[0-9a-f]+";
    GROWTH_HEADER = r"heap profile: *([0-9]+): *([0-9]+) *\[ *([0-9]+): *([0-9]+) *\] @ growthz?";
    FRAGMENTATION_HEADER = r"heap profile: *([0-9]+): *([0-9]+) *\[ *([0-9]+): *([0-9]+) *\] @ fragmentationz?";
    THREADZ_START = r"--- threadz [0-9]+ ---";
    THREAD_START = r"--- Thread ([0-9A-Fa-f]+) \(name: (.*)/([0-9]+)\) stack: ---";
    ATTRIBUTE = r"([0-9A-Za-z_ ]+)=([0-9A-Za-z_ ]+)";
    JAVA_SAMPLE = r" *([0-9]+) +([0-9]+) +@ +([ x0-9a-f]*)";
    JAVA_LOCATION = r"^[\t\n\f\r ]*0x([0-9A-Fa-f]+)[\t\n\f\r ]+(.*)[\t\n\f\r ]*$";
    JAVA_FILE_LINE = r"^(.*)[\t\n\f\r ]+\((.+):(-?[0-9]+)\)$";
    JAVA_PATH = r"^(.*)[\t\n\f\r ]+\((.*)\)$";
}

fn text(b: &[u8]) -> String {
    String::from_utf8_lossy(b).into_owned()
}

/// strings.TrimSpace.
fn trim_space(s: &[u8]) -> &[u8] {
    let mut s = s;
    while let Some(c) = s
        .utf8_chunks()
        .next()
        .and_then(|c| c.valid().chars().next())
        .filter(|c| c.is_whitespace())
    {
        s = &s[c.len_utf8()..];
    }
    loop {
        let end = (s.len().saturating_sub(4)..s.len()).find_map(|i| {
            std::str::from_utf8(&s[i..])
                .ok()
                .and_then(|t| t.chars().last())
        });
        match end {
            Some(c) if c.is_whitespace() => s = &s[..s.len() - c.len_utf8()],
            _ => break,
        }
    }
    s
}

fn space_or_comment(line: &[u8]) -> bool {
    let t = trim_space(line);
    t.is_empty() || t[0] == b'#'
}

fn memory_map_sentinel(line: &[u8]) -> bool {
    let has = |n: &[u8]| line.windows(n.len()).any(|w| w == n);
    has(b"--- Memory map: ---") || has(b"MAPPED_LIBRARIES:")
}

/// bufio.Scanner with ScanLines and the default 64 KB token limit.
struct Scanner<'a> {
    data: &'a [u8],
    pos: usize,
    token: &'a [u8],
    err: Option<&'static str>,
}

impl<'a> Scanner<'a> {
    fn new(data: &'a [u8]) -> Self {
        Scanner {
            data,
            pos: 0,
            token: b"",
            err: None,
        }
    }
    fn scan(&mut self) -> bool {
        self.token = b"";
        if self.err.is_some() || self.pos >= self.data.len() {
            return false;
        }
        let rest = &self.data[self.pos..];
        let (line, used) = match rest.iter().position(|&c| c == b'\n') {
            Some(i) if i < 1 << 16 => (&rest[..i], i + 1),
            None if rest.len() < 1 << 16 => (rest, rest.len()),
            _ => {
                self.err = Some(TOO_LONG);
                return false;
            }
        };
        self.token = line.strip_suffix(b"\r").unwrap_or(line);
        self.pos += used;
        true
    }
    fn check(&self) -> Result<(), String> {
        self.err.map_or(Ok(()), |e| Err(e.into()))
    }
}

fn num_error(func: &str, s: &[u8], range: bool) -> String {
    format!(
        "strconv.{func}: parsing {}: {}",
        quote(s),
        if range {
            "value out of range"
        } else {
            "invalid syntax"
        }
    )
}

/// strconv.ParseUint for bit size 64.
fn parse_uint(s0: &[u8], base: u32) -> Result<u64, (bool, String)> {
    let fail = |range| (range, num_error("ParseUint", s0, range));
    if s0.is_empty() {
        return Err(fail(false));
    }
    let base0 = base == 0;
    let (mut base, mut s) = (base, s0);
    if base0 {
        base = 10;
        if s[0] == b'0' {
            match s.get(1).map(u8::to_ascii_lowercase) {
                Some(b'b') if s.len() >= 3 => (base, s) = (2, &s[2..]),
                Some(b'o') if s.len() >= 3 => (base, s) = (8, &s[2..]),
                Some(b'x') if s.len() >= 3 => (base, s) = (16, &s[2..]),
                _ => (base, s) = (8, &s[1..]),
            }
        }
    }
    let cutoff = u64::MAX / u64::from(base) + 1;
    let mut n = 0u64;
    let mut underscores = false;
    for &c in s {
        let d = match c.to_ascii_lowercase() {
            b'_' if base0 => {
                underscores = true;
                continue;
            }
            c @ b'0'..=b'9' => c - b'0',
            c @ b'a'..=b'z' => c - b'a' + 10,
            _ => return Err(fail(false)),
        };
        if u32::from(d) >= base {
            return Err(fail(false));
        }
        if n >= cutoff {
            return Err(fail(true));
        }
        n = n
            .checked_mul(u64::from(base))
            .and_then(|n| n.checked_add(u64::from(d)))
            .ok_or_else(|| fail(true))?;
    }
    if underscores && !underscores_ok(s0) {
        return Err(fail(false));
    }
    Ok(n)
}

/// strconv.ParseInt for bit size 64.
fn parse_int(s0: &[u8], base: u32) -> Result<i64, String> {
    if s0.is_empty() {
        return Err(num_error("ParseInt", s0, false));
    }
    let (neg, s) = match s0[0] {
        b'+' => (false, &s0[1..]),
        b'-' => (true, &s0[1..]),
        _ => (false, s0),
    };
    let un = match parse_uint(s, base) {
        Ok(n) => n,
        Err((true, _)) => u64::MAX,
        Err((false, _)) => return Err(num_error("ParseInt", s0, false)),
    };
    let cutoff = 1u64 << 63;
    if !neg && un >= cutoff || neg && un > cutoff {
        return Err(num_error("ParseInt", s0, true));
    }
    Ok(if neg {
        (un as i64).wrapping_neg()
    } else {
        un as i64
    })
}

fn hex_addresses(s: &[u8]) -> Result<Vec<u64>, String> {
    HEX_NUMBER
        .find_iter(s)
        .map(|m| {
            parse_uint(m.as_bytes(), 0).map_err(|_| {
                format!(
                    "failed to parse as hex 64-bit number: {}",
                    text(m.as_bytes())
                )
            })
        })
        .collect()
}

/// The profile being built: locations per address in first-seen order.
#[derive(Default)]
struct Builder {
    profile: Profile,
    by_address: HashMap<u64, usize>,
    addresses: Vec<u64>,
}

impl Builder {
    fn new(types: &[(&str, &str)]) -> Self {
        let mut b = Builder::default();
        b.profile.types = types
            .iter()
            .map(|(t, u)| (t.to_string(), u.to_string()))
            .collect();
        b
    }
    fn location(&mut self, address: u64) -> usize {
        *self.by_address.entry(address).or_insert_with(|| {
            self.addresses.push(address);
            self.profile.locations.push(Location {
                id: self.addresses.len() as u64,
                lines: vec![],
            });
            self.addresses.len() - 1
        })
    }
    fn sample(&mut self, addresses: &[u64], values: Vec<i64>) {
        let locations = addresses.iter().map(|&a| Some(self.location(a))).collect();
        self.profile.samples.push(ProfSample {
            locations,
            values,
            labels: vec![],
        });
    }
    fn done(self) -> Profile {
        self.profile
    }
}

/// parseAdditionalSections and the memory map after it, which can only fail in the scanner.
fn additional(s: &mut Scanner) -> Result<(), String> {
    while !memory_map_sentinel(s.token) && s.scan() {}
    s.check()?;
    while s.scan() {}
    s.check()
}

pub fn parse(data: &[u8]) -> Result<Profile, String> {
    for parser in [cpu, heap, go_count, thread, contention, java] {
        match parser(data) {
            Err(e) if e == UNRECOGNIZED => continue,
            result => return result,
        }
    }
    Err(UNRECOGNIZED.into())
}

fn go_count(data: &[u8]) -> Result<Profile, String> {
    let mut s = Scanner::new(data);
    while s.scan() && space_or_comment(s.token) {}
    s.check()?;
    let Some(m) = COUNT_START.captures(s.token) else {
        return Err(UNRECOGNIZED.into());
    };
    let kind = text(&m[1]);
    let mut b = Builder::new(&[(&kind, "count")]);
    while s.scan() {
        let line = s.token;
        if space_or_comment(line) {
            continue;
        }
        if line.starts_with(b"---") {
            break;
        }
        let m = COUNT.captures(line).ok_or(MALFORMED)?;
        let n = parse_int(&m[1], 0).map_err(|_| MALFORMED)?;
        let mut addrs = vec![];
        for field in m[2]
            .split(|c| c.is_ascii_whitespace())
            .filter(|f| !f.is_empty())
        {
            addrs.push(parse_uint(field, 0).map_err(|_| MALFORMED)?.wrapping_sub(1));
        }
        b.sample(&addrs, vec![n]);
    }
    s.check()?;
    additional(&mut s)?;
    Ok(b.done())
}

type Word = fn(&[u8]) -> Option<(u64, &[u8])>;

fn words(width: usize, big: bool) -> Word {
    match (width, big) {
        (4, false) => |b| {
            Some((
                u64::from(u32::from_le_bytes(b.get(..4)?.try_into().ok()?)),
                &b[4..],
            ))
        },
        (4, true) => |b| {
            Some((
                u64::from(u32::from_be_bytes(b.get(..4)?.try_into().ok()?)),
                &b[4..],
            ))
        },
        (_, false) => |b| Some((u64::from_le_bytes(b.get(..8)?.try_into().ok()?), &b[8..])),
        _ => |b| Some((u64::from_be_bytes(b.get(..8)?.try_into().ok()?), &b[8..])),
    }
}

fn cpu(data: &[u8]) -> Result<Profile, String> {
    for word in [
        words(4, false),
        words(4, true),
        words(8, false),
        words(8, true),
    ] {
        let mut rest = Some(data);
        let mut n = [0u64; 5];
        for v in &mut n {
            (*v, rest) = rest.and_then(word).map_or((0, None), |(x, r)| (x, Some(r)));
        }
        let Some(rest) = rest else { continue };
        if n[0] == 0 && n[1] == 3 && n[4] == 0 && n[3] > 0 && n[2] <= 1 {
            let java = n[2] == 1;
            let period = (n[3] as i64).wrapping_mul(1000);
            let mut b = Builder::new(&[("samples", "count"), ("cpu", "nanoseconds")]);
            let rest = cpu_samples(rest, word, !java, period, &mut b)?;
            if java {
                java_locations(rest, &mut b)?;
                let profile = b.done();
                profile.check_valid()?;
                return Ok(profile);
            }
            let mut s = Scanner::new(rest);
            while s.scan() {}
            s.check()?;
            return Ok(b.done());
        }
    }
    Err(UNRECOGNIZED.into())
}

fn cpu_samples<'a>(
    mut b: &'a [u8],
    word: Word,
    adjust: bool,
    period: i64,
    out: &mut Builder,
) -> Result<&'a [u8], String> {
    let next = |b: &'a [u8]| word(b).map_or((0, None), |(v, r)| (v, Some(r)));
    while !b.is_empty() {
        let (count, rest) = next(b);
        let (nstk, rest) = rest.map_or((0, None), next);
        let Some(rest) = rest.filter(|r| nstk <= (r.len() / 4) as u64) else {
            return Err(UNRECOGNIZED.into());
        };
        let mut current = Some(rest);
        let mut addrs = Vec::with_capacity(nstk as usize);
        for _ in 0..nstk {
            let (a, r) = current.map_or((0, None), next);
            addrs.push(a);
            current = r;
        }
        b = current.unwrap_or_default();
        if count == 0 && nstk == 1 && addrs[0] == 0 {
            break;
        }
        for (i, a) in addrs.iter_mut().enumerate() {
            if adjust && i > 0 {
                *a = a.wrapping_sub(1);
            }
        }
        out.sample(
            &addrs,
            vec![count as i64, (count as i64).wrapping_mul(period)],
        );
    }
    Ok(b)
}

fn heap(data: &[u8]) -> Result<Profile, String> {
    let mut s = Scanner::new(data);
    if !s.scan() {
        s.check()?;
        return Err(UNRECOGNIZED.into());
    }
    let line = s.token;
    let (mut sampling, mut period, mut alloc) = ("", 0i64, false);
    if let Some(h) = HEAP_HEADER.captures(line) {
        if !h[6].is_empty() {
            period = parse_int(&h[6], 10).map_err(|_| UNRECOGNIZED)?;
        }
        alloc = (h[3] != h[1] && &h[3] != b"0") || (h[4] != h[2] && &h[4] != b"0");
        match &h[5] {
            b"heapz_v2" | b"heap_v2" => sampling = "v2",
            b"heapprofile" => period = 1,
            b"heap" => (sampling, period) = ("v2", period / 2),
            _ => return Err(UNRECOGNIZED.into()),
        }
    } else if GROWTH_HEADER.is_match(line) || FRAGMENTATION_HEADER.is_match(line) {
        period = 1;
    } else {
        return Err(UNRECOGNIZED.into());
    }
    let mut b = Builder::new(if alloc {
        &[
            ("alloc_objects", "count"),
            ("alloc_space", "bytes"),
            ("inuse_objects", "count"),
            ("inuse_space", "bytes"),
        ]
    } else {
        &[("objects", "count"), ("space", "bytes")]
    });
    while s.scan() {
        let line = trim_space(s.token);
        if space_or_comment(line) {
            continue;
        }
        if memory_map_sentinel(line) {
            break;
        }
        let data = HEAP_SAMPLE
            .captures(line)
            .ok_or("unexpected number of sample values: got 0, want 6")?;
        let mut values = vec![];
        let mut add = |count: &[u8], size: &[u8], label: &str| -> Result<(), String> {
            let malformed = |e: String| format!("malformed sample: {}: {e}", text(line));
            let mut count = parse_int(count, 10).map_err(malformed)?;
            let mut size = parse_int(size, 10).map_err(malformed)?;
            if count == 0 && size != 0 {
                return Err(format!("{label} count was 0 but {label} bytes was {size}"));
            }
            if count != 0 && sampling == "v2" {
                (count, size) = scale(count, size, period);
            }
            values.extend([count, size]);
            Ok(())
        };
        if alloc {
            add(&data[3], &data[4], "allocation")?;
        }
        add(&data[1], &data[2], "inuse")?;
        let addrs = hex_addresses(&data[5])
            .map_err(|e| format!("malformed sample: {}: {e}", text(line)))?;
        let addrs: Vec<u64> = addrs.iter().map(|a| a.wrapping_sub(1)).collect();
        b.sample(&addrs, values);
    }
    s.check()?;
    additional(&mut s)?;
    Ok(b.done())
}

/// scaleHeapSample.
fn scale(count: i64, size: i64, rate: i64) -> (i64, i64) {
    if count == 0 || size == 0 {
        return (0, 0);
    }
    if rate <= 1 {
        return (count, size);
    }
    let avg = size as f64 / count as f64;
    let scale = 1. / (1. - (-avg / rate as f64).exp());
    ((count as f64 * scale) as i64, (size as f64 * scale) as i64)
}

fn contention(data: &[u8]) -> Result<Profile, String> {
    let mut s = Scanner::new(data);
    if !s.scan() {
        s.check()?;
        return Err(UNRECOGNIZED.into());
    }
    let first = s.token;
    if ![&b"--- contentionz "[..], b"--- mutex:", b"--- contention:"]
        .iter()
        .any(|p| first.starts_with(p))
    {
        return Err(UNRECOGNIZED.into());
    }
    let mut b = Builder::new(&[("contentions", "count"), ("delay", "nanoseconds")]);
    let (mut hz, mut period) = (0i64, 1i64);
    while s.scan() {
        let line = trim_space(s.token);
        if space_or_comment(line) {
            continue;
        }
        if line.starts_with(b"---") {
            break;
        }
        let Some(eq) = line.iter().position(|&c| c == b'=') else {
            break;
        };
        let (key, value) = (trim_space(&line[..eq]), trim_space(&line[eq + 1..]));
        let number = || parse_int(value, 0).map_err(|_| UNRECOGNIZED.to_string());
        match key {
            b"cycles/second" => hz = number()?,
            b"sampling period" => period = number()?,
            b"ms since reset" => {
                b.profile.duration_nanos = number()?.wrapping_mul(1_000_000);
            }
            b"discarded samples" => {}
            _ => return Err(UNRECOGNIZED.into()),
        }
    }
    s.check()?;
    loop {
        let line = trim_space(s.token);
        if line.starts_with(b"---") {
            break;
        }
        if !space_or_comment(line) {
            let m = CONTENTION_SAMPLE.captures(line).ok_or(UNRECOGNIZED)?;
            let malformed = |e: String| format!("malformed sample: {}: {e}", text(line));
            let mut v1 = parse_int(&m[1], 10).map_err(malformed)?;
            let mut v2 = parse_int(&m[2], 10).map_err(malformed)?;
            if period > 0 {
                if hz > 0 {
                    let ghz = hz as f64 / 1e9;
                    v1 = (v1 as f64 * period as f64 / ghz) as i64;
                }
                v2 = v2.wrapping_mul(period);
            }
            let addrs = hex_addresses(&m[3]).map_err(malformed)?;
            let addrs: Vec<u64> = addrs.iter().map(|a| a.wrapping_sub(1)).collect();
            b.sample(&addrs, vec![v2, v1]);
        }
        if !s.scan() {
            break;
        }
    }
    s.check()?;
    additional(&mut s)?;
    Ok(b.done())
}

fn thread(data: &[u8]) -> Result<Profile, String> {
    let mut s = Scanner::new(data);
    while s.scan() && space_or_comment(s.token) {}
    let mut line = s.token;
    if THREADZ_START.is_match(line) {
        while s.scan() {
            line = s.token;
            if memory_map_sentinel(line) || line.starts_with(b"-") {
                break;
            }
        }
    } else if !THREAD_START.is_match(line) {
        return Err(UNRECOGNIZED.into());
    }
    let mut b = Builder::new(&[("thread", "count")]);
    while !memory_map_sentinel(line) {
        if line.starts_with(b"---- no stack trace for") {
            break;
        }
        if !THREAD_START.is_match(line) {
            return Err(UNRECOGNIZED.into());
        }
        let mut addrs = vec![];
        let mut same = false;
        let mut next: &[u8] = b"";
        while s.scan() {
            next = trim_space(s.token);
            if next.is_empty() {
                continue;
            }
            if next.starts_with(b"---") {
                break;
            }
            if next.windows(23).any(|w| w == b"same as previous thread") {
                same = true;
                continue;
            }
            let found = hex_addresses(next)
                .map_err(|e| format!("malformed sample: {}: {e}", text(next)))?;
            addrs.extend(found);
        }
        s.check()?;
        line = next;
        if same || addrs.is_empty() {
            if let Some(last) = b.profile.samples.last_mut() {
                last.values[0] = last.values[0].wrapping_add(1);
            }
            continue;
        }
        for (i, a) in addrs.iter_mut().enumerate() {
            if i > 0 {
                *a = a.wrapping_sub(1);
            }
        }
        b.sample(&addrs, vec![1]);
    }
    additional(&mut s)?;
    Ok(b.done())
}

fn java(data: &[u8]) -> Result<Profile, String> {
    let Some(newline) = data.iter().position(|&c| c == b'\n') else {
        return Err(UNRECOGNIZED.into());
    };
    let kind = match trim_space(&data[..newline]) {
        b"--- heapz 1 ---" => "heap",
        b"--- contentionz 1 ---" => "contention",
        _ => return Err(UNRECOGNIZED.into()),
    };
    let mut b = Builder::default();
    let mut period = 0i64;
    let mut rest = &data[newline + 1..];
    while let Some(nl) = rest.iter().position(|&c| c == b'\n') {
        let line = trim_space(&rest[..nl]);
        if !line.is_empty() {
            let Some(h) = ATTRIBUTE.captures(line) else {
                break;
            };
            let (attribute, value) = (trim_space(&h[1]), trim_space(&h[2]));
            let failed = |e: String| format!("failed to parse attribute {}: {e}", text(line));
            match (kind, attribute) {
                (_, b"format") => {
                    if value != b"java" {
                        return Err(UNRECOGNIZED.into());
                    }
                }
                ("heap", b"resolution") => {
                    b.profile.types = vec![
                        ("inuse_objects".into(), "count".into()),
                        ("inuse_space".into(), text(value)),
                    ]
                }
                ("contention", b"resolution") => {
                    b.profile.types = vec![
                        ("contentions".into(), "count".into()),
                        ("delay".into(), text(value)),
                    ]
                }
                ("contention", b"sampling period") => {
                    period = parse_int(value, 0).map_err(failed)?
                }
                ("contention", b"ms since reset") => {
                    b.profile.duration_nanos =
                        parse_int(value, 0).map_err(failed)?.wrapping_mul(1_000_000)
                }
                _ => return Err(UNRECOGNIZED.into()),
            }
        }
        rest = &rest[nl + 1..];
    }
    while let Some(nl) = rest.iter().position(|&c| c == b'\n') {
        let line = trim_space(&rest[..nl]);
        if !line.is_empty() {
            let Some(m) = JAVA_SAMPLE.captures(line) else {
                break;
            };
            let addrs = hex_addresses(&m[3])
                .map_err(|e| format!("malformed sample: {}: {e}", text(line)))?;
            let parsing = |e: String| format!("parsing sample {}: {e}", text(line));
            let mut v0 = parse_int(&m[2], 0).map_err(parsing)?;
            let mut v1 = parse_int(&m[1], 0).map_err(parsing)?;
            match kind {
                "heap" => {
                    if v0 == 0 {
                        return Err(format!(
                            "parsing sample {}: second value must be non-zero",
                            text(line)
                        ));
                    }
                    (v0, v1) = scale(v0, v1, 524288);
                }
                _ if period != 0 => {
                    v0 = v0.wrapping_mul(period);
                    v1 = v1.wrapping_mul(period);
                }
                _ => {}
            }
            b.sample(&addrs, vec![v0, v1]);
        }
        rest = &rest[nl + 1..];
    }
    java_locations(rest, &mut b)?;
    let profile = b.done();
    profile.check_valid()?;
    Ok(profile)
}

/// parseJavaLocations: names the locations it finds; the others keep no lines.
fn java_locations(data: &[u8], b: &mut Builder) -> Result<(), String> {
    let mut functions: HashMap<Vec<u8>, usize> = HashMap::new();
    for raw in data.split_inclusive(|&c| c == b'\n') {
        let line = trim_space(raw);
        if line.is_empty() {
            continue;
        }
        let Some(m) = JAVA_LOCATION.captures(line) else {
            continue;
        };
        let address = parse_uint(&m[1], 16)
            .map_err(|(_, e)| format!("parsing sample {}: {e}", text(line)))?;
        let Some(&loc) = b.by_address.get(&address) else {
            continue;
        };
        let rest = &m[2];
        let name: Vec<u8> = if let Some(f) = JAVA_FILE_LINE.captures(rest) {
            f[1].to_vec()
        } else if let Some(f) = JAVA_PATH.captures(rest) {
            f[1].to_vec()
        } else if rest.windows(18).any(|w| w == b"generated stub/JIT") {
            b"STUB".to_vec()
        } else {
            rest.to_vec()
        };
        let next = functions.len();
        let f = *functions.entry(name.clone()).or_insert_with(|| {
            b.profile.functions.push(Function {
                id: next as u64 + 1,
                name: text(&name),
            });
            next
        });
        b.profile.locations[loc].lines = vec![Some(f)];
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strconv() {
        assert_eq!(parse_int(b"0x10", 0), Ok(16));
        assert_eq!(parse_int(b"010", 0), Ok(8));
        assert_eq!(parse_int(b"1_000", 0), Ok(1000));
        assert_eq!(
            parse_int(b"09", 0).unwrap_err(),
            r#"strconv.ParseInt: parsing "09": invalid syntax"#
        );
        assert_eq!(
            parse_int(b"99999999999999999999", 10).unwrap_err(),
            r#"strconv.ParseInt: parsing "99999999999999999999": value out of range"#
        );
        assert_eq!(parse_int(b"-9223372036854775808", 10), Ok(i64::MIN));
    }

    #[test]
    fn formats() {
        assert!(parse(b"goroutine profile: total 2\n1 @ 0x1 0x2\n").is_ok());
        assert_eq!(
            parse(b"goroutine profile: total 2\nx @ 0x1\n").unwrap_err(),
            MALFORMED
        );
        assert_eq!(
            parse(b"heap profile: 1: 2 [3: 4] @ heap/1048576\n1: 2 [3: 4] @ 0x1 0xfffffffffffffffff\n").unwrap_err(),
            "malformed sample: 1: 2 [3: 4] @ 0x1 0xfffffffffffffffff: failed to parse as hex 64-bit number: 0xfffffffffffffffff"
        );
        assert_eq!(
            parse(b"heap profile: 1: 2 [3: 4] @ heap/1048576\n0: 2 [3: 4] @ 0x1\n").unwrap_err(),
            "inuse count was 0 but inuse bytes was 2"
        );
        assert_eq!(
            parse(b"--- contention:\ncycles/second=x\n").unwrap_err(),
            UNRECOGNIZED
        );
        let java = parse(b"--- heapz 1 ---\nformat = java\nresolution = bytes\n10 20 @ 0xa\n0xa com.Foo.bar (Foo.java:3)\n").unwrap();
        assert_eq!(java.functions[0].name, "com.Foo.bar");
        assert_eq!(
            parse(b"--- contentionz 1 ---\nformat = java\n1 2 @ 0xa\n").unwrap_err(),
            "missing sample type information"
        );
        assert_eq!(parse(&[b'x'; 70000]).unwrap_err(), TOO_LONG);
    }
}
