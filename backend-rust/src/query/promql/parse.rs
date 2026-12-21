use super::lex::*;
use super::tables::{ACT, CHK, DEF, EXCA, PACT, PGO, R1, R2, TOK1, TOK2};
use crate::query::loki::go_regex_error;
use crate::query::params::{float, quote, underscores_ok};
use promql_parser::label::Matcher;
use promql_parser::parser::token::{T_EQL, T_EQL_REGEX, T_NEQ, T_NEQ_REGEX};

const LAST: i32 = 1439;
const FLAG: i32 = -1000;
const PRIVATE: i32 = 57344;
const EOF_CODE: i32 = 1;
const ERR_CODE: i32 = 2;

type Range = (i64, i64);

#[derive(Clone, Copy, PartialEq, Debug)]
enum Ty {
    None,
    Vector,
    Scalar,
    Matrix,
    Str,
    Unknown,
}

use Ty::{Matrix as M, Scalar as S, Str as T, Vector as V};

fn documented(t: Ty) -> &'static str {
    match t {
        V => "instant vector",
        M => "range vector",
        S => "scalar",
        T => "string",
        Ty::None => "none",
        Ty::Unknown => "",
    }
}

fn raw(t: Ty) -> &'static str {
    match t {
        V => "vector",
        M => "matrix",
        S => "scalar",
        T => "string",
        Ty::None => "none",
        Ty::Unknown => "",
    }
}

#[derive(Clone, Copy, Debug)]
struct Func {
    name: &'static str,
    args: &'static [Ty],
    variadic: i64,
    ret: Ty,
    experimental: bool,
}

macro_rules! functions {
    ($(($name:literal, [$($arg:ident),*], $variadic:literal, $ret:ident, $experimental:literal),)*) => {
        &[$(Func { name: $name, args: &[$($arg),*], variadic: $variadic, ret: $ret, experimental: $experimental }),*]
    };
}

const FUNCTIONS: &[Func] = functions![
    ("abs", [V], 0, V, false),
    ("absent", [V], 0, V, false),
    ("absent_over_time", [M], 0, V, false),
    ("acos", [V], 0, V, false),
    ("acosh", [V], 0, V, false),
    ("asin", [V], 0, V, false),
    ("asinh", [V], 0, V, false),
    ("atan", [V], 0, V, false),
    ("atanh", [V], 0, V, false),
    ("avg_over_time", [M], 0, V, false),
    ("ceil", [V], 0, V, false),
    ("changes", [M], 0, V, false),
    ("clamp", [V, S, S], 0, V, false),
    ("clamp_max", [V, S], 0, V, false),
    ("clamp_min", [V, S], 0, V, false),
    ("cos", [V], 0, V, false),
    ("cosh", [V], 0, V, false),
    ("count_over_time", [M], 0, V, false),
    ("days_in_month", [V], 1, V, false),
    ("day_of_month", [V], 1, V, false),
    ("day_of_week", [V], 1, V, false),
    ("day_of_year", [V], 1, V, false),
    ("deg", [V], 0, V, false),
    ("end", [], 0, S, true),
    ("delta", [M], 0, V, false),
    ("deriv", [M], 0, V, false),
    ("exp", [V], 0, V, false),
    ("first_over_time", [M], 0, V, false),
    ("floor", [V], 0, V, false),
    ("histogram_avg", [V], 0, V, false),
    ("histogram_count", [V], 0, V, false),
    ("histogram_sum", [V], 0, V, false),
    ("histogram_stddev", [V], 0, V, false),
    ("histogram_stdvar", [V], 0, V, false),
    ("histogram_fraction", [S, S, V], 0, V, false),
    ("histogram_quantile", [S, V], 0, V, false),
    ("histogram_quantiles", [V, T, S, S], 9, V, true),
    ("double_exponential_smoothing", [M, S, S], 0, V, true),
    ("hour", [V], 1, V, false),
    ("idelta", [M], 0, V, false),
    ("increase", [M], 0, V, false),
    ("info", [V, V], 1, V, true),
    ("integral", [M, S], 1, V, true),
    ("irate", [M], 0, V, false),
    ("label_replace", [V, T, T, T, T], 0, V, false),
    ("label_join", [V, T, T, T], -1, V, false),
    ("max_of", [S, S], 0, S, true),
    ("last_over_time", [M], 0, V, false),
    ("min_of", [S, S], 0, S, true),
    ("ln", [V], 0, V, false),
    ("log10", [V], 0, V, false),
    ("log2", [V], 0, V, false),
    ("mad_over_time", [M], 0, V, true),
    ("max_over_time", [M], 0, V, false),
    ("min_over_time", [M], 0, V, false),
    ("ts_of_first_over_time", [M], 0, V, true),
    ("ts_of_max_over_time", [M], 0, V, true),
    ("ts_of_min_over_time", [M], 0, V, true),
    ("ts_of_last_over_time", [M], 0, V, true),
    ("minute", [V], 1, V, false),
    ("month", [V], 1, V, false),
    ("pi", [], 0, S, false),
    ("predict_linear", [M, S], 0, V, false),
    ("present_over_time", [M], 0, V, false),
    ("quantile_over_time", [S, M], 0, V, false),
    ("rad", [V], 0, V, false),
    ("range", [], 0, S, true),
    ("rate", [M], 0, V, false),
    ("resets", [M], 0, V, false),
    ("round", [V, S], 1, V, false),
    ("scalar", [V], 0, S, false),
    ("sgn", [V], 0, V, false),
    ("sin", [V], 0, V, false),
    ("sinh", [V], 0, V, false),
    ("sort", [V], 0, V, false),
    ("sort_desc", [V], 0, V, false),
    ("sort_by_label", [V, T], -1, V, true),
    ("sort_by_label_desc", [V, T], -1, V, true),
    ("sqrt", [V], 0, V, false),
    ("start", [], 0, S, true),
    ("start_timestamp", [V], 0, V, true),
    ("step", [], 0, S, true),
    ("stddev_over_time", [M], 0, V, false),
    ("stdvar_over_time", [M], 0, V, false),
    ("sum_over_time", [M], 0, V, false),
    ("tan", [V], 0, V, false),
    ("tanh", [V], 0, V, false),
    ("time", [], 0, S, false),
    ("timestamp", [V], 0, V, false),
    ("vector", [S], 0, V, false),
    ("year", [V], 1, V, false),
];

#[derive(Clone, Copy, PartialEq, Debug)]
enum Card {
    OneToOne,
    ManyToOne,
    OneToMany,
    ManyToMany,
}

#[derive(Debug)]
struct Selector {
    name: String,
    matchers: Vec<Matcher>,
    range: Range,
    offset: i64,
    offset_expr: bool,
    at: bool,
    preprocessor: i32,
    anchored: bool,
    smoothed: bool,
}

#[derive(Debug)]
struct Binary {
    op: i32,
    lhs: Option<Node>,
    rhs: Option<Node>,
    returns_bool: bool,
    matching: bool,
    card: Card,
    labels: Vec<String>,
    on: bool,
    include: Vec<String>,
    fill: bool,
}

#[derive(Debug)]
enum Node {
    Number {
        val: f64,
        range: Range,
    },
    Str {
        range: Range,
    },
    Vector(Box<Selector>),
    Matrix {
        selector: Box<Node>,
        end: i64,
    },
    Subquery {
        expr: Box<Node>,
        end: i64,
        offset: i64,
        offset_expr: bool,
        at: bool,
        preprocessor: i32,
    },
    Call {
        func: Option<Func>,
        args: Vec<Node>,
        range: Range,
    },
    Aggregate {
        op: i32,
        param: Option<Box<Node>>,
        expr: Option<Box<Node>>,
        range: Range,
    },
    Binary(Box<Binary>),
    Unary {
        expr: Box<Node>,
        start: i64,
    },
    Paren {
        expr: Box<Node>,
        range: Range,
    },
    Duration {
        op: i32,
        lhs: Option<Box<Node>>,
        rhs: Option<Box<Node>>,
        start: i64,
        end: i64,
    },
    List(Vec<Node>),
}

impl Node {
    fn range(&self) -> Range {
        match self {
            Node::Number { range, .. }
            | Node::Str { range }
            | Node::Call { range, .. }
            | Node::Aggregate { range, .. }
            | Node::Paren { range, .. } => *range,
            Node::Vector(v) => v.range,
            Node::Matrix { selector, end } => (selector.range().0, *end),
            Node::Subquery { expr, end, .. } => (expr.range().0, *end),
            Node::Binary(b) => (
                b.lhs.as_ref().map_or(0, |n| n.range().0),
                b.rhs.as_ref().map_or(0, |n| n.range().1),
            ),
            Node::Unary { expr, start } => (*start, expr.range().1),
            Node::Duration {
                op,
                lhs,
                rhs,
                start,
                end,
            } => match (lhs, rhs) {
                _ if *op == MIN_OF || *op == MAX_OF => (*start, *end),
                (None, None) => (*start, *end),
                (Some(l), None) => (*start, l.range().1),
                (None, Some(r)) => (*start, r.range().1),
                (Some(l), Some(r)) => (l.range().0, r.range().1),
            },
            Node::List(list) => match (list.first(), list.last()) {
                (Some(first), Some(last)) => (first.range().0, last.range().1),
                _ => (-1, -1),
            },
        }
    }

    fn ty(&self) -> Ty {
        match self {
            Node::Number { .. } | Node::Duration { .. } => S,
            Node::Str { .. } => T,
            Node::Vector(_) | Node::Aggregate { .. } => V,
            Node::Matrix { .. } | Node::Subquery { .. } => M,
            Node::Call { func, .. } => func.map_or(Ty::Unknown, |f| f.ret),
            Node::Binary(b) => {
                let scalar = |n: &Option<Node>| n.as_ref().is_some_and(|n| n.ty() == S);
                if scalar(&b.lhs) && scalar(&b.rhs) {
                    S
                } else {
                    V
                }
            }
            Node::Unary { expr, .. } | Node::Paren { expr, .. } => expr.ty(),
            Node::List(_) => Ty::None,
        }
    }
}

#[derive(Default)]
struct Sym {
    node: Option<Node>,
    item: Item,
    matchers: Option<Vec<Matcher>>,
    matcher: Option<Matcher>,
    strings: Option<Vec<String>>,
    float: f64,
}

struct Panic;

type Step<T = ()> = Result<T, Panic>;

fn expr(node: Option<Node>) -> Step<Node> {
    match node {
        Some(Node::List(_)) | None => Err(Panic),
        Some(n) => Ok(n),
    }
}

fn list(node: Option<Node>) -> Step<Vec<Node>> {
    match node {
        Some(Node::List(list)) => Ok(list),
        _ => Err(Panic),
    }
}

fn number(node: Option<Node>) -> Step<(f64, Range)> {
    match node {
        Some(Node::Number { val, range }) => Ok((val, range)),
        _ => Err(Panic),
    }
}

fn zero() -> Node {
    Node::Number {
        val: 0.0,
        range: (0, 0),
    }
}

fn binary(node: &mut Option<Node>) -> Step<&mut Binary> {
    match node {
        Some(Node::Binary(b)) => Ok(b),
        _ => Err(Panic),
    }
}

fn out_of_range(val: f64) -> bool {
    let limit = (1u64 << 63) as f64 / 1e9;
    val > limit || val < -limit
}

fn go_float(x: f64) -> String {
    match x {
        x if x.is_nan() => "NaN".into(),
        f64::INFINITY => "+Inf".into(),
        f64::NEG_INFINITY => "-Inf".into(),
        x => format!("{x:.6}"),
    }
}

// Go's strconv.ParseInt(s, 0, 64).
fn go_int(s: &str) -> Option<i64> {
    if s.contains('_') && !underscores_ok(s.as_bytes()) {
        return None;
    }
    let t = s.replace('_', "");
    let lower = t.to_ascii_lowercase();
    let (digits, radix) = if let Some(rest) = lower.strip_prefix("0x") {
        (rest, 16)
    } else if let Some(rest) = lower.strip_prefix("0b") {
        (rest, 2)
    } else if let Some(rest) = lower.strip_prefix("0o") {
        (rest, 8)
    } else if lower.len() > 1 && lower.starts_with('0') {
        (&lower[1..], 8)
    } else {
        (lower.as_str(), 10)
    };
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_alphanumeric()) {
        return None;
    }
    i64::from_str_radix(digits, radix).ok()
}

// Prometheus' model.ParseDuration, in nanoseconds.
fn model_duration(s: &str) -> Result<i64, String> {
    let invalid = || format!("not a valid duration string: {}", quote(s.as_bytes()));
    if s == "0" {
        return Ok(0);
    }
    if s.is_empty() {
        return Err("empty duration string".into());
    }
    let (mut rest, mut total, mut last) = (s, 0u64, 0);
    while !rest.is_empty() {
        let digits = rest.len() - rest.trim_start_matches(|c: char| c.is_ascii_digit()).len();
        if digits == 0 {
            return Err(invalid());
        }
        let n: u64 = rest[..digits].parse().map_err(|_| invalid())?;
        rest = &rest[digits..];
        let end = rest
            .find(|c: char| c.is_ascii_digit())
            .unwrap_or(rest.len());
        let unit = &rest[..end];
        rest = &rest[end..];
        if unit.is_empty() {
            return Err(invalid());
        }
        let (order, mult) = match unit {
            "ms" => (7, 1_000_000u64),
            "s" => (6, 1_000_000_000),
            "m" => (5, 60_000_000_000),
            "h" => (4, 3_600_000_000_000),
            "d" => (3, 86_400_000_000_000),
            "w" => (2, 604_800_000_000_000),
            "y" => (1, 31_536_000_000_000_000),
            _ => {
                return Err(format!(
                    "unknown unit {} in duration {}",
                    quote(unit.as_bytes()),
                    quote(s.as_bytes())
                ));
            }
        };
        if order <= last {
            return Err(invalid());
        }
        last = order;
        if n > (1u64 << 63) / mult {
            return Err("duration out of range".into());
        }
        total += n * mult;
        if total > i64::MAX as u64 {
            return Err("duration out of range".into());
        }
    }
    Ok(total as i64)
}

// strutil.Unquote of a string the lexer accepted.
fn unquote(s: &str) -> Vec<u8> {
    if s.len() < 2 {
        return vec![];
    }
    let inner = &s[1..s.len() - 1];
    if s.starts_with('`') {
        return inner.as_bytes().to_vec();
    }
    let mut out = vec![];
    let mut chars = inner.chars();
    let digits = |chars: &mut std::str::Chars, n: usize, radix: u32| {
        (0..n).fold(0u32, |x, _| {
            x * radix + chars.next().and_then(|c| c.to_digit(radix)).unwrap_or(0)
        })
    };
    while let Some(c) = chars.next() {
        if c != '\\' {
            out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes());
            continue;
        }
        let byte = |b: u8| vec![b];
        let bytes = match chars.next() {
            Some('a') => byte(7),
            Some('b') => byte(8),
            Some('f') => byte(12),
            Some('n') => byte(b'\n'),
            Some('r') => byte(b'\r'),
            Some('t') => byte(b'\t'),
            Some('v') => byte(11),
            Some(d @ '0'..='7') => {
                let x = (d as u32 - '0' as u32) * 64 + digits(&mut chars, 2, 8);
                byte(x as u8)
            }
            Some('x') => byte(digits(&mut chars, 2, 16) as u8),
            Some(u @ ('u' | 'U')) => {
                let x = digits(&mut chars, if u == 'u' { 4 } else { 8 }, 16);
                let c = char::from_u32(x).unwrap_or('\u{FFFD}');
                c.encode_utf8(&mut [0; 4]).as_bytes().to_vec()
            }
            Some(c) => c.encode_utf8(&mut [0; 4]).as_bytes().to_vec(),
            None => vec![],
        };
        out.extend(bytes)
    }
    out
}

fn position(query: &str, pos: i64) -> String {
    if query.is_empty() {
        return "unknown position".into();
    }
    if pos < 0 || pos as usize > query.len() {
        return "invalid position".into();
    }
    let head = &query.as_bytes()[..pos as usize];
    let line = 1 + head.iter().filter(|b| **b == b'\n').count();
    let last = head
        .iter()
        .rposition(|b| *b == b'\n')
        .map_or(-1, |i| i as i64);
    format!("{line}:{}", pos - last)
}

struct Parser<'a> {
    lex: Lexer<'a>,
    lval: Item,
    inject: Option<i32>,
    last_closing: i64,
    errors: Vec<(i64, String)>,
    result: Option<Node>,
    whole_ms: bool,
}

impl<'a> Parser<'a> {
    fn new(input: &'a str, start: i32) -> Self {
        Parser {
            lex: Lexer::new(input),
            lval: Item::default(),
            inject: Some(start),
            last_closing: 0,
            errors: vec![],
            result: None,
            whole_ms: false,
        }
    }

    fn err(&mut self, start: i64, message: String) {
        self.errors.push((start, message))
    }

    fn first_error(&self) -> Option<String> {
        self.errors.first().map(|(pos, message)| {
            format!("{}: parse error: {message}", position(self.lex.input, *pos))
        })
    }

    fn unexpected(&mut self, context: &str, expected: &str) {
        if self.lval.typ == ERROR {
            return;
        }
        let mut message = format!("unexpected {}", self.lval.desc());
        if !context.is_empty() {
            message += " in ";
            message += context;
        }
        if !expected.is_empty() {
            message += ", expected ";
            message += expected;
        }
        self.err(self.lval.pos, message)
    }

    fn lex(&mut self) -> i32 {
        if let Some(t) = self.inject.take() {
            return t;
        }
        loop {
            self.lval = self.lex.next_item();
            if self.lval.typ != COMMENT {
                break;
            }
        }
        match self.lval.typ {
            ERROR => {
                let message = self.lval.val.clone();
                self.err(self.lex.start as i64, message);
                return 0;
            }
            EOF => self.inject = Some(0),
            RIGHT_BRACE | RIGHT_PAREN | RIGHT_BRACKET | DURATION | NUMBER => {
                self.last_closing = self.lval.end()
            }
            _ => {}
        }
        self.lval.typ
    }

    fn token(&mut self) -> (i32, i32) {
        let ch = self.lex();
        let token = if ch <= 0 {
            TOK1[0] as i32
        } else if (PRIVATE..PRIVATE + TOK2.len() as i32).contains(&ch) {
            TOK2[(ch - PRIVATE) as usize] as i32
        } else {
            0
        };
        (ch, if token == 0 { TOK2[1] as i32 } else { token })
    }

    // goyacc's yyParse.
    fn run(&mut self) -> Step {
        let at = |table: &[i16], i: i32| table[i as usize] as i32;
        let mut stack: Vec<(i32, Sym)> = vec![];
        let (mut state, mut val) = (0, Sym::default());
        let (mut ch, mut token, mut errflag) = (-1, -1, 0);
        'stack: loop {
            stack.push((state, std::mem::take(&mut val)));
            'state: loop {
                let mut n = at(&PACT, state);
                if n > FLAG {
                    if ch < 0 {
                        (ch, token) = self.token();
                    }
                    n += token;
                    if (0..LAST).contains(&n) {
                        n = at(&ACT, n);
                        if at(&CHK, n) == token {
                            (ch, token) = (-1, -1);
                            val = Sym {
                                item: self.lval.clone(),
                                ..Default::default()
                            };
                            state = n;
                            if errflag > 0 {
                                errflag -= 1
                            }
                            continue 'stack;
                        }
                    }
                }
                n = at(&DEF, state);
                if n == -2 {
                    if ch < 0 {
                        (ch, token) = self.token();
                    }
                    let mut xi = 0;
                    while !(at(&EXCA, xi) == -1 && at(&EXCA, xi + 1) == state) {
                        xi += 2
                    }
                    xi += 2;
                    loop {
                        n = at(&EXCA, xi);
                        if n < 0 || n == token {
                            break;
                        }
                        xi += 2
                    }
                    n = at(&EXCA, xi + 1);
                    if n < 0 {
                        return Ok(());
                    }
                }
                if n == 0 {
                    if errflag == 3 {
                        if token == EOF_CODE {
                            return Ok(());
                        }
                        (ch, token) = (-1, -1);
                        continue 'state;
                    }
                    errflag = 3;
                    while let Some((top, _)) = stack.last() {
                        let m = at(&PACT, *top) + ERR_CODE;
                        if (0..LAST).contains(&m) {
                            let s = at(&ACT, m);
                            if at(&CHK, s) == ERR_CODE {
                                state = s;
                                continue 'stack;
                            }
                        }
                        stack.pop();
                    }
                    return Ok(());
                }
                let split = stack.len() - at(&R2, n) as usize;
                let dollars: Vec<Sym> = stack.drain(split..).map(|(_, s)| s).collect();
                let lhs = at(&R1, n);
                let g = at(&PGO, lhs);
                let j = g + stack.last().map_or(0, |(s, _)| *s) + 1;
                state = if j >= LAST {
                    at(&ACT, g)
                } else {
                    let s = at(&ACT, j);
                    if at(&CHK, s) != -lhs { at(&ACT, g) } else { s }
                };
                val = self.action(n, dollars)?;
                continue 'stack;
            }
        }
    }

    fn number(&mut self, val: &str) -> f64 {
        if let Some(n) = go_int(val) {
            return n as f64;
        }
        if let Some(f) = float(val) {
            return f;
        }
        let hex = val.len() > 1 && val[1..].starts_with(['x', 'X']);
        let overflow = !hex
            && val
                .replace('_', "")
                .parse::<f64>()
                .is_ok_and(f64::is_infinite);
        let why = if overflow {
            "value out of range"
        } else {
            "invalid syntax"
        };
        let message = format!(
            "error parsing number: strconv.ParseFloat: parsing {}: {why}",
            quote(val.as_bytes())
        );
        self.err(self.lval.pos, message);
        0.0
    }

    fn duration(&mut self, item: &Item) -> f64 {
        match model_duration(&item.val) {
            Ok(ns) => ns as f64 / 1e9,
            Err(e) => {
                self.err(item.pos, e);
                0.0
            }
        }
    }

    fn aggregate(
        &mut self,
        op: &Item,
        modifier: Option<Node>,
        args: Option<Node>,
        overread: bool,
    ) -> Step<Node> {
        if !matches!(modifier, Some(Node::Aggregate { .. })) {
            return Err(Panic);
        }
        let args = list(args)?;
        let mut range = (op.pos, self.last_closing);
        if overread {
            range.1 = self.lex.prev_right_paren(self.last_closing)
        }
        let mut node = Node::Aggregate {
            op: op.typ,
            param: None,
            expr: None,
            range,
        };
        if args.is_empty() {
            self.err(
                range.0,
                "no arguments for aggregate expression provided".into(),
            );
            return Ok(node);
        }
        let mut wanted = 1;
        if matches!(
            op.typ,
            TOPK | BOTTOMK | COUNT_VALUES | QUANTILE | LIMITK | LIMIT_RATIO
        ) {
            if matches!(op.typ, LIMITK | LIMIT_RATIO) {
                let name = type_str(op.typ).unwrap_or_default();
                self.err(range.0, format!("{name}() is experimental and must be enabled with --enable-feature=promql-experimental-functions"));
                return Ok(node);
            }
            wanted = 2;
        }
        if args.len() != wanted {
            self.err(
                range.0,
                format!(
                    "wrong number of arguments for aggregate expression provided, expected {wanted}, got {}",
                    args.len()
                ),
            );
            return Ok(node);
        }
        let mut args = args.into_iter();
        if let Node::Aggregate { param, expr, .. } = &mut node {
            if wanted == 2 {
                *param = args.next().map(Box::new)
            }
            *expr = args.next().map(Box::new)
        }
        Ok(node)
    }

    fn binary(
        &mut self,
        lhs: Option<Node>,
        op: &Item,
        modifiers: Option<Node>,
        rhs: Option<Node>,
    ) -> Step<Node> {
        let Some(Node::Binary(mut b)) = modifiers else {
            return Err(Panic);
        };
        b.lhs = Some(expr(lhs)?);
        b.rhs = Some(expr(rhs)?);
        b.op = op.typ;
        if b.fill {
            let node = Node::Binary(b);
            self.err(
                node.range().0,
                "binop fill modifiers are experimental and not enabled".into(),
            );
            return Ok(node);
        }
        Ok(Node::Binary(b))
    }

    fn label_matcher(&mut self, label: &Item, op: &Item, value: &Item) -> Option<Matcher> {
        let value = String::from_utf8_lossy(&unquote(&value.val)).into_owned();
        let id = match op.typ {
            EQL => T_EQL,
            NEQ => T_NEQ,
            EQL_REGEX => T_EQL_REGEX,
            _ => T_NEQ_REGEX,
        };
        match Matcher::new_matcher(id, label.val.clone(), value.clone()) {
            Ok(m) => Some(m),
            Err(e) => {
                let reason = regex::Regex::new(&value)
                    .err()
                    .map_or(e, |e| go_regex_error(&value, &e.to_string()));
                self.err(label.pos, format!("error parsing regexp: {reason}"));
                None
            }
        }
    }

    // addOffset and addOffsetExpr.
    fn offset(&mut self, node: &mut Option<Node>, offset: i64, by_expr: bool) -> Step {
        let node = node.as_mut().ok_or(Panic)?;
        let start = node.range().0;
        let (current, current_expr, end) = match node {
            Node::Vector(v) => (&mut v.offset, &mut v.offset_expr, &mut v.range.1),
            Node::Matrix { selector, end } => match selector.as_mut() {
                Node::Vector(v) => (&mut v.offset, &mut v.offset_expr, end),
                _ => {
                    self.err(start, "ranges only allowed for vector selectors".into());
                    return Ok(());
                }
            },
            Node::Subquery {
                offset,
                offset_expr,
                end,
                ..
            } => (offset, offset_expr, end),
            _ => {
                self.err(start, "offset modifier must be preceded by an instant vector selector or range vector selector or a subquery".into());
                return Ok(());
            }
        };
        let twice = *current != 0 || *current_expr;
        if !twice {
            if by_expr {
                *current_expr = true
            } else {
                *current = offset
            }
        }
        *end = self.last_closing;
        if twice {
            self.err(start, "offset may not be set multiple times".into())
        }
        Ok(())
    }

    fn anchor(&mut self, node: &mut Option<Node>, smoothed: bool) -> Step {
        let node = node.as_mut().ok_or(Panic)?;
        let start = node.range().0;
        let name = if smoothed { "smoothed" } else { "anchored" };
        let selector = match node {
            Node::Vector(v) => v,
            Node::Matrix { selector, .. } => match selector.as_mut() {
                Node::Vector(v) => v,
                _ => return Ok(()),
            },
            Node::Subquery { .. } => {
                self.err(
                    start,
                    format!("{name} modifier is not supported for subqueries"),
                );
                return Ok(());
            }
            _ => {
                self.err(start, format!("{name} modifier not implemented"));
                return Ok(());
            }
        };
        let conflict = if smoothed {
            selector.smoothed = true;
            selector.anchored
        } else {
            selector.anchored = true;
            selector.smoothed
        };
        if conflict {
            self.err(
                start,
                "anchored and smoothed modifiers cannot be used together".into(),
            );
        }
        Ok(())
    }

    // setTimestamp and setAtModifierPreprocessor.
    fn at(&mut self, node: &mut Option<Node>, timestamp: Option<f64>, preprocessor: i32) -> Step {
        let node = node.as_mut().ok_or(Panic)?;
        let start = node.range().0;
        if let Some(ts) = timestamp
            && (!ts.is_finite() || ts >= i64::MAX as f64 || ts <= i64::MIN as f64)
        {
            self.err(
                start,
                format!("timestamp out of bounds for @ modifier: {}", go_float(ts)),
            );
        }
        let (at, current, end) = match node {
            Node::Vector(v) => (&mut v.at, &mut v.preprocessor, &mut v.range.1),
            Node::Matrix { selector, end } => match selector.as_mut() {
                Node::Vector(v) => (&mut v.at, &mut v.preprocessor, end),
                _ => {
                    self.err(start, "ranges only allowed for vector selectors".into());
                    return Ok(());
                }
            },
            Node::Subquery {
                at,
                preprocessor,
                end,
                ..
            } => (at, preprocessor, end),
            _ => {
                self.err(start, "@ modifier must be preceded by an instant vector selector or range vector selector or a subquery".into());
                return Ok(());
            }
        };
        if *at || *current == START || *current == END {
            self.err(start, "@ <timestamp> may not be set multiple times".into());
            return Ok(());
        }
        if timestamp.is_some() {
            *at = true
        } else {
            *current = preprocessor
        }
        *end = self.last_closing;
        Ok(())
    }

    fn unary_duration(&mut self, op: &Item, node: Option<Node>, wrapped: bool) -> Node {
        let Ok(mut e) = expr(node) else {
            self.err(
                op.pos,
                "expected number literal or duration expression".into(),
            );
            return zero();
        };
        if wrapped {
            let (start, end) = e.range();
            e = wrap(e, start, end)
        }
        match e {
            Node::Duration { .. } if op.typ == SUB => Node::Duration {
                op: SUB,
                lhs: None,
                rhs: Some(Box::new(e)),
                start: op.pos,
                end: 0,
            },
            Node::Duration { .. } => e,
            Node::Number { mut val, range } => {
                if op.typ == SUB {
                    val = -val
                }
                if out_of_range(val) {
                    self.err(op.pos, "duration out of range".into());
                    return zero();
                }
                Node::Number {
                    val,
                    range: (op.pos, range.1),
                }
            }
            _ => {
                self.err(
                    op.pos,
                    "expected number literal or duration expression".into(),
                );
                zero()
            }
        }
    }

    fn function(&mut self, name: &Item, args: Option<Node>) -> Step<Node> {
        let func = FUNCTIONS.iter().find(|f| f.name == name.val).copied();
        match func {
            None => self.err(
                name.pos,
                format!("unknown function with name {}", quote(name.val.as_bytes())),
            ),
            Some(f) if f.experimental => self.err(
                name.pos,
                format!("function {} is not enabled", quote(name.val.as_bytes())),
            ),
            _ => {}
        }
        Ok(Node::Call {
            func,
            args: list(args)?,
            range: (name.pos, self.last_closing),
        })
    }

    fn action(&mut self, n: i32, mut d: Vec<Sym>) -> Step<Sym> {
        let mut v = if d.is_empty() {
            Sym::default()
        } else {
            std::mem::take(&mut d[0])
        };
        let take = |d: &mut Vec<Sym>, i: usize| d.get_mut(i).and_then(|s| s.node.take());
        match n {
            3 => self.err(0, "no expression found in input".into()),
            4 | 5 => self.result = take(&mut d, 1),
            7 => self.unexpected("", ""),
            23 => {
                v.node = Some(self.aggregate(&v.item, take(&mut d, 1), take(&mut d, 2), false)?)
            }
            24 => {
                v.node = Some(self.aggregate(&v.item, take(&mut d, 2), take(&mut d, 1), false)?)
            }
            25 => {
                let placeholder = aggregate_placeholder();
                v.node = Some(self.aggregate(&v.item, placeholder, take(&mut d, 1), true)?)
            }
            26 => {
                self.unexpected("aggregation", "");
                let placeholder = aggregate_placeholder();
                v.node =
                    Some(self.aggregate(&v.item, placeholder, Some(Node::List(vec![])), false)?)
            }
            27 | 28 => v.node = aggregate_placeholder(),
            29..=46 => {
                let (op, modifiers, rhs) = (d[1].item.clone(), d[2].node.take(), d[3].node.take());
                v.node = Some(self.binary(v.node.take(), &op, modifiers, rhs)?)
            }
            48 | 49 => {
                v.node = Some(Node::Binary(Box::new(Binary {
                    op: 0,
                    lhs: None,
                    rhs: None,
                    returns_bool: n == 49,
                    matching: true,
                    card: Card::OneToOne,
                    labels: vec![],
                    on: false,
                    include: vec![],
                    fill: false,
                })))
            }
            50 | 51 => {
                let labels = d[2].strings.take().unwrap_or_default();
                let b = binary(&mut v.node)?;
                b.labels = labels;
                b.on |= n == 51
            }
            54 | 55 => {
                let include = d[2].strings.take().unwrap_or_default();
                let b = binary(&mut v.node)?;
                b.card = if n == 54 {
                    Card::ManyToOne
                } else {
                    Card::OneToMany
                };
                b.include = include
            }
            57..=59 => {
                number(d[2].node.take())?;
                binary(&mut v.node)?.fill = true
            }
            60 | 61 => {
                number(d[2].node.take())?;
                number(d[4].node.take())?;
                binary(&mut v.node)?.fill = true
            }
            62 | 63 => v.strings = d[1].strings.take(),
            64 => v.strings = Some(vec![]),
            65 => {
                self.unexpected("grouping opts", "\"(\"");
                v.strings = None
            }
            66 => {
                let mut strings = v.strings.take().unwrap_or_default();
                strings.push(d[2].item.val.clone());
                v.strings = Some(strings)
            }
            67 => v.strings = Some(vec![v.item.val.clone()]),
            68 => self.unexpected("grouping opts", "\",\" or \")\""),
            69 => {
                if v.item.val.is_empty() {
                    self.err(v.item.pos, "invalid label name for grouping: \"\"".into())
                }
            }
            70 => {
                let unquoted = unquote(&v.item.val);
                if unquoted.is_empty() || std::str::from_utf8(&unquoted).is_err() {
                    self.err(
                        v.item.pos,
                        format!("invalid label name for grouping: {}", quote(&unquoted)),
                    )
                }
                v.item.pos += 1;
                v.item.val = String::from_utf8_lossy(&unquoted).into_owned()
            }
            71 => {
                self.unexpected("grouping opts", "label");
                v.item = Item::default()
            }
            72 => {
                let (val, range) = number(take(&mut d, 1))?;
                v.node = Some(Node::Number { val, range })
            }
            73 => {
                let (mut val, range) = number(take(&mut d, 2))?;
                if d[1].item.typ == SUB {
                    val = -val
                }
                v.node = Some(Node::Number {
                    val,
                    range: (d[1].item.pos, range.1),
                })
            }
            74..=78 => v.node = Some(self.function(&v.item, take(&mut d, 1))?),
            79 => v.node = take(&mut d, 1),
            80 => v.node = Some(Node::List(vec![])),
            81 => {
                let mut args = list(v.node.take())?;
                args.push(expr(take(&mut d, 2))?);
                v.node = Some(Node::List(args))
            }
            82 => v.node = Some(Node::List(vec![expr(v.node.take())?])),
            83 => self.err(
                d[1].item.pos,
                "trailing commas not allowed in function call args".into(),
            ),
            84 => {
                v.node = Some(Node::Paren {
                    expr: Box::new(expr(take(&mut d, 1))?),
                    range: (v.item.pos, d[2].item.end()),
                })
            }
            85 | 285 | 297 => {
                if let Some(Node::Number { val, range }) = &v.node {
                    let (val, start) = (*val, range.0);
                    if n == 85 && (val <= 0.0 || self.whole_ms && (val * 1000.0).trunc() <= 0.0) {
                        self.err(start, "duration must be greater than 0".into());
                        v.node = Some(zero())
                    } else if n != 85 && out_of_range(val) {
                        self.err(start, "duration out of range".into());
                        v.node = Some(zero())
                    }
                } else if n != 85 {
                    return Err(Panic);
                }
            }
            86 => match take(&mut d, 2) {
                Some(Node::Number { val, .. }) => {
                    let ns = (val * 1e9).round();
                    self.offset(&mut v.node, ns as i64, false)?
                }
                Some(Node::Duration { .. }) => self.offset(&mut v.node, 0, true)?,
                _ => return Err(Panic),
            },
            87 => self.unexpected("offset", "number, duration, step(), or range()"),
            88 => self.anchor(&mut v.node, false)?,
            89 => self.anchor(&mut v.node, true)?,
            90 => {
                let ts = d[2].float;
                self.at(&mut v.node, Some(ts), 0)?
            }
            91 => {
                let op = d[2].item.typ;
                self.at(&mut v.node, None, op)?
            }
            92 => self.unexpected("@", "timestamp"),
            95 => {
                let message = match &v.node {
                    Some(Node::Vector(s)) if s.offset != 0 || s.offset_expr => {
                        Some("no offset modifiers allowed before range")
                    }
                    Some(Node::Vector(s)) if s.at || s.preprocessor != 0 => {
                        Some("no @ modifiers allowed before range")
                    }
                    Some(Node::Vector(_)) => None,
                    _ => Some("ranges only allowed for vector selectors"),
                };
                if let Some(message) = message {
                    self.err(d[1].item.pos, message.into())
                }
                v.node = Some(Node::Matrix {
                    selector: Box::new(expr(v.node.take())?),
                    end: self.last_closing,
                })
            }
            96 | 97 => {
                let end = d[if n == 96 { 5 } else { 4 }].item.pos + 1;
                v.node = Some(Node::Subquery {
                    expr: Box::new(expr(v.node.take())?),
                    end,
                    offset: 0,
                    offset_expr: false,
                    at: false,
                    preprocessor: 0,
                })
            }
            98 => self.unexpected("subquery selector", "\"]\""),
            99 => self.unexpected(
                "subquery selector",
                "number, duration, step(), range(), or \"]\"",
            ),
            100 => self.unexpected("subquery or range", "\":\" or \"]\""),
            101 => self.unexpected(
                "subquery or range selector",
                "number, duration, step(), or range()",
            ),
            102 => {
                v.node = Some(match take(&mut d, 1) {
                    Some(Node::Number { mut val, range }) => {
                        if v.item.typ == SUB {
                            val = -val
                        }
                        Node::Number {
                            val,
                            range: (v.item.pos, range.1),
                        }
                    }
                    other => Node::Unary {
                        expr: Box::new(expr(other)?),
                        start: v.item.pos,
                    },
                })
            }
            103 => {
                let Some(Node::Vector(mut s)) = take(&mut d, 1) else {
                    return Err(Panic);
                };
                s.range.0 = v.item.pos;
                s.name = v.item.val.clone();
                v.node = Some(Node::Vector(assemble(s)))
            }
            104 => {
                v.node = Some(Node::Vector(assemble(selector(
                    v.item.val.clone(),
                    vec![],
                    (v.item.pos, v.item.end()),
                ))))
            }
            105 => {
                let Some(Node::Vector(s)) = v.node.take() else {
                    return Err(Panic);
                };
                v.node = Some(Node::Vector(assemble(s)))
            }
            106..=108 => {
                let (matchers, close) = match n {
                    106 => (d[1].matchers.take().unwrap_or_default(), d[2].item.end()),
                    107 => (d[1].matchers.take().unwrap_or_default(), d[3].item.end()),
                    _ => (vec![], d[1].item.end()),
                };
                v.node = Some(Node::Vector(selector(
                    String::new(),
                    matchers,
                    (v.item.pos, close),
                )))
            }
            109 => {
                if let (Some(list), Some(m)) = (v.matchers.as_mut(), d[2].matcher.take()) {
                    list.push(m)
                }
            }
            110 => v.matchers = Some(v.matcher.take().into_iter().collect()),
            111 => self.unexpected("label matching", "\",\" or \"}\""),
            112 | 113 => {
                let (op, value) = (d[1].item.clone(), d[2].item.clone());
                v.matcher = self.label_matcher(&v.item, &op, &value)
            }
            114 => {
                v.matcher = Some(Matcher::new(
                    promql_parser::label::MatchOp::Equal,
                    "__name__",
                    &v.item.val,
                ))
            }
            115 | 116 => {
                self.unexpected("label matching", "string");
                v.matcher = None
            }
            117 => {
                self.unexpected("label matching", "label matching operator");
                v.matcher = None
            }
            118 => {
                self.unexpected("label matching", "identifier or \"}\"");
                v.matcher = None
            }
            270 => {
                let val = self.number(&v.item.val.clone());
                v.node = Some(Node::Number {
                    val,
                    range: (v.item.pos, v.item.end()),
                })
            }
            271 => {
                let item = v.item.clone();
                v.node = Some(Node::Number {
                    val: self.duration(&item),
                    range: (item.pos, item.end()),
                })
            }
            272 => v.float = self.number(&v.item.val.clone()),
            273 => {
                let item = v.item.clone();
                v.float = self.duration(&item)
            }
            274 => v.float = d[1].float,
            275 => v.float = -d[1].float,
            281 => {
                v.node = Some(Node::Str {
                    range: (v.item.pos, v.item.end()),
                })
            }
            282 => {
                v.item = Item {
                    typ: METRIC_IDENTIFIER,
                    pos: v.item.pos,
                    val: String::from_utf8_lossy(&unquote(&v.item.val)).into_owned(),
                }
            }
            283 => v.strings = None,
            286 => {
                let (mut val, range) = number(take(&mut d, 1))?;
                if v.item.typ == SUB {
                    val = -val
                }
                v.node = Some(if out_of_range(val) {
                    self.err(v.item.pos, "duration out of range".into());
                    zero()
                } else {
                    Node::Number {
                        val,
                        range: (v.item.pos, range.1),
                    }
                })
            }
            287 | 288 | 305 | 306 => {
                v.node = Some(Node::Duration {
                    op: if matches!(n, 287 | 305) { STEP } else { RANGE },
                    lhs: None,
                    rhs: None,
                    start: v.item.pos,
                    end: d[2].item.end(),
                })
            }
            289 | 290 => {
                let inner = Node::Duration {
                    op: if n == 289 { STEP } else { RANGE },
                    lhs: None,
                    rhs: None,
                    start: d[1].item.pos,
                    end: d[3].item.end(),
                };
                v.node = Some(Node::Duration {
                    op: v.item.typ,
                    lhs: None,
                    rhs: Some(Box::new(inner)),
                    start: v.item.pos,
                    end: 0,
                })
            }
            291 | 307 => {
                let (lhs, rhs) = (expr(take(&mut d, 2))?, expr(take(&mut d, 4))?);
                v.node = Some(Node::Duration {
                    op: v.item.typ,
                    lhs: Some(Box::new(lhs)),
                    rhs: Some(Box::new(rhs)),
                    start: v.item.pos,
                    end: d[5].item.end(),
                })
            }
            292 => {
                let (lhs, rhs) = (expr(take(&mut d, 3))?, expr(take(&mut d, 5))?);
                let end = d[6].item.end();
                let inner = Node::Duration {
                    op: d[1].item.typ,
                    lhs: Some(Box::new(lhs)),
                    rhs: Some(Box::new(rhs)),
                    start: d[1].item.pos,
                    end,
                };
                v.node = Some(Node::Duration {
                    op: v.item.typ,
                    lhs: None,
                    rhs: Some(Box::new(inner)),
                    start: v.item.pos,
                    end,
                })
            }
            293 => {
                let op = v.item.clone();
                v.node = Some(self.unary_duration(&op, take(&mut d, 2), true))
            }
            298 => {
                let op = v.item.clone();
                v.node = Some(self.unary_duration(&op, take(&mut d, 1), false))
            }
            299..=304 => {
                let rhs = take(&mut d, 2);
                let op = d[1].item.clone();
                let by_zero = matches!(rhs, Some(Node::Number { val, .. }) if val == 0.0);
                v.node = Some(if matches!(n, 302 | 303) && by_zero {
                    let what = if n == 302 {
                        "division by zero"
                    } else {
                        "modulo by zero"
                    };
                    self.err(op.pos, what.into());
                    zero()
                } else {
                    Node::Duration {
                        op: op.typ,
                        lhs: Some(Box::new(expr(v.node.take())?)),
                        rhs: Some(Box::new(expr(rhs)?)),
                        start: 0,
                        end: 0,
                    }
                })
            }
            309 => {
                let e = expr(take(&mut d, 1))?;
                v.node = Some(wrap(e, v.item.pos, d[2].item.end()))
            }
            _ => {}
        }
        Ok(v)
    }

    // checkAST.
    fn check(&mut self, node: &mut Node) -> Ty {
        let typ = node.ty();
        let start = node.range().0;
        match node {
            Node::List(list) => {
                for e in list {
                    if self.check(e) == Ty::None {
                        let at = e.range().0;
                        self.err(at, "expression must not have type none".into())
                    }
                }
            }
            Node::Aggregate {
                op, param, expr, ..
            } => {
                let op = *op;
                if let Some(e) = expr {
                    self.expect(e, V, "aggregation expression")
                }
                if let Some(p) = param {
                    if matches!(op, TOPK | BOTTOMK | QUANTILE | LIMITK | LIMIT_RATIO) {
                        self.expect(p, S, "aggregation parameter")
                    }
                    if op == COUNT_VALUES {
                        self.expect(p, T, "aggregation parameter")
                    }
                }
            }
            Node::Binary(b) => {
                let (Some(lhs), Some(rhs)) = (b.lhs.as_mut(), b.rhs.as_mut()) else {
                    return typ;
                };
                let lt = self.check(lhs);
                let rt = self.check(rhs);
                let input = self.lex.input;
                let input = input.as_bytes();
                let mut op_start = lhs.range().1;
                while input
                    .get(op_start as usize)
                    .is_some_and(|c| matches!(c, b' ' | b'\t' | b'\n' | b'\r'))
                {
                    op_start += 1
                }
                let comparison = matches!(b.op, EQLC | NEQ | LTE | LSS | GTE | GTR);
                let set = matches!(b.op, LAND | LOR | LUNLESS);
                let name = quote(type_str(b.op).unwrap_or_default().as_bytes());
                if b.returns_bool && !comparison {
                    self.err(
                        op_start,
                        "bool modifier can only be used on comparison operators".into(),
                    )
                }
                if comparison && !b.returns_bool && rhs.ty() == S && lhs.ty() == S {
                    self.err(
                        op_start,
                        "comparisons between scalars must use BOOL modifier".into(),
                    )
                }
                if set && b.card == Card::OneToOne {
                    b.card = Card::ManyToMany
                }
                for l1 in &b.labels {
                    for l2 in &b.include {
                        if l1 == l2 && b.on {
                            self.err(
                                op_start,
                                format!(
                                    "label {} must not occur in ON and GROUP clause at once",
                                    quote(l1.as_bytes())
                                ),
                            )
                        }
                    }
                }
                if lt != S && lt != V {
                    let at = lhs.range().0;
                    self.err(
                        at,
                        "binary expression must contain only scalar and instant vector types"
                            .into(),
                    )
                }
                if rt != S && rt != V {
                    let at = rhs.range().0;
                    self.err(
                        at,
                        "binary expression must contain only scalar and instant vector types"
                            .into(),
                    )
                }
                if (lt != V || rt != V) && b.matching {
                    if !b.labels.is_empty() {
                        self.err(
                            start,
                            "vector matching only allowed between instant vectors".into(),
                        )
                    }
                    if b.fill {
                        self.err(
                            start,
                            "filling in missing series only allowed between instant vectors".into(),
                        )
                    }
                    b.matching = false
                } else if set {
                    if matches!(b.card, Card::OneToMany | Card::ManyToOne) {
                        self.err(start, format!("no grouping allowed for {name} operation"))
                    }
                    if b.card != Card::ManyToMany {
                        self.err(start, "set operations must always be many-to-many".into())
                    }
                    if b.fill {
                        self.err(
                            start,
                            "filling in missing series not allowed for set operators".into(),
                        )
                    }
                }
                if (lt == S || rt == S) && set {
                    self.err(
                        start,
                        format!("set operator {name} not allowed in binary scalar expression"),
                    )
                }
            }
            Node::Call { func, args, .. } => {
                let Some(f) = *func else {
                    return typ;
                };
                let (nargs, got) = (f.args.len() as i64, args.len() as i64);
                let name = quote(f.name.as_bytes());
                if f.variadic == 0 {
                    if nargs != got {
                        self.err(
                            start,
                            format!("expected {nargs} argument(s) in call to {name}, got {got}"),
                        )
                    }
                } else {
                    let na = nargs - 1;
                    if na > got {
                        self.err(
                            start,
                            format!(
                                "expected at least {na} argument(s) in call to {name}, got {got}"
                            ),
                        )
                    } else if f.variadic > 0 && na + f.variadic < got {
                        let most = na + f.variadic;
                        self.err(
                            start,
                            format!(
                                "expected at most {most} argument(s) in call to {name}, got {got}"
                            ),
                        )
                    }
                }
                for (i, arg) in args.iter_mut().enumerate() {
                    let mut i = i;
                    if i >= f.args.len() {
                        if f.variadic == 0 {
                            break;
                        }
                        i = f.args.len() - 1
                    }
                    let t = self.check(arg);
                    if t != f.args[i] {
                        let at = arg.range().0;
                        self.err(
                            at,
                            format!(
                                "expected type {} in call to function {name}, got {}",
                                documented(f.args[i]),
                                documented(t)
                            ),
                        )
                    }
                }
            }
            Node::Paren { expr, .. } => {
                self.check(expr);
            }
            Node::Unary { expr, .. } => {
                let t = self.check(expr);
                if t != S && t != V {
                    self.err(
                        start,
                        format!(
                            "unary expression only allowed on expressions of type scalar or instant vector, got {}",
                            quote(documented(t).as_bytes())
                        ),
                    )
                }
            }
            Node::Subquery { expr, .. } => {
                let t = self.check(expr);
                if t != V {
                    self.err(
                        start,
                        format!(
                            "subquery is only allowed on instant vector, got {} instead",
                            raw(t)
                        ),
                    )
                }
            }
            Node::Matrix { selector, .. } => {
                self.check(selector);
            }
            Node::Vector(s) => {
                if !s.name.is_empty() {
                    if let Some((_, rest)) = s.matchers.split_last() {
                        for m in rest.iter().filter(|m| m.name == "__name__") {
                            let message = format!(
                                "metric name must not be set twice: {} or {}",
                                quote(s.name.as_bytes()),
                                quote(m.value.as_bytes())
                            );
                            self.err(start, message)
                        }
                    }
                } else if s.matchers.iter().all(|m| m.is_match("")) {
                    self.err(
                        start,
                        "vector selector must contain at least one non-empty matcher".into(),
                    )
                }
            }
            Node::Number { .. } | Node::Str { .. } => {}
            Node::Duration { .. } => {
                self.err(start, "unknown node type: *parser.DurationExpr".into())
            }
        }
        typ
    }

    fn expect(&mut self, node: &mut Node, want: Ty, context: &str) {
        let t = self.check(node);
        if t != want {
            let at = node.range().0;
            self.err(
                at,
                format!(
                    "expected type {} in {context}, got {}",
                    documented(want),
                    documented(t)
                ),
            )
        }
    }
}

fn aggregate_placeholder() -> Option<Node> {
    Some(Node::Aggregate {
        op: 0,
        param: None,
        expr: None,
        range: (0, 0),
    })
}

fn wrap(e: Node, start: i64, end: i64) -> Node {
    match e {
        Node::Duration { .. } => e,
        e => Node::Duration {
            op: ADD,
            lhs: None,
            rhs: Some(Box::new(e)),
            start,
            end,
        },
    }
}

fn selector(name: String, matchers: Vec<Matcher>, range: Range) -> Box<Selector> {
    Box::new(Selector {
        name,
        matchers,
        range,
        offset: 0,
        offset_expr: false,
        at: false,
        preprocessor: 0,
        anchored: false,
        smoothed: false,
    })
}

fn assemble(mut s: Box<Selector>) -> Box<Selector> {
    if !s.name.is_empty() {
        s.matchers.push(Matcher::new(
            promql_parser::label::MatchOp::Equal,
            "__name__",
            &s.name,
        ))
    }
    s
}

// Runs the parser on a thread of its own: checking a deeply nested query recurses.
fn deep<T: Send>(f: impl FnOnce() -> T + Send) -> T {
    std::thread::scope(|scope| {
        std::thread::Builder::new()
            .stack_size(64 << 20)
            .spawn_scoped(scope, f)
            .expect("parser thread")
            .join()
            .unwrap_or_else(|e| std::panic::resume_unwind(e))
    })
}

// Go's parser.ParseExpr, as far as its answer: the text of its first error.
pub fn expression(query: &str) -> Result<(), String> {
    parse_expression(query, false)
}

// What a query answers before it runs: Go parses the query again from its text, where a range
// is written in whole milliseconds, so one under 1ms reads as 0s.
pub fn evaluable(query: &str) -> Result<(), String> {
    parse_expression(query, true)
}

fn parse_expression(query: &str, whole_ms: bool) -> Result<(), String> {
    deep(|| {
        let mut p = Parser::new(query, START_EXPRESSION);
        p.whole_ms = whole_ms;
        if p.run().is_err() {
            return Err("unexpected error".to_string());
        }
        if p.errors.is_empty() {
            let Some(mut node) = p.result.take() else {
                return Err("unexpected error".to_string());
            };
            p.check(&mut node);
        }
        p.first_error().map_or(Ok(()), Err)
    })
}

/// What promql-parser's tree loses and Go's printer needs, node by node in printing order.
pub enum Mark {
    Node,
    /// A number literal as written, which tells a duration (1m) from a number (60).
    Number(String),
    /// A string literal's bytes, which need not be UTF-8.
    Str(Vec<u8>),
    /// A unary operator, `+` included, which promql-parser drops.
    Unary(u8),
    /// A selector's label matcher values in source order, as bytes, which need not be UTF-8.
    Selector(Vec<Vec<u8>>),
}

// The values of the label matchers inside a selector's braces, as written.
fn matcher_values(text: &str) -> Vec<Vec<u8>> {
    let b = text.as_bytes();
    let Some(mut i) = text.find('{').map(|i| i + 1) else {
        return vec![];
    };
    let quoted = |i: usize| -> Option<usize> {
        let q = *b.get(i)?;
        let mut j = i + 1;
        while j < b.len() && b[j] != q {
            j += if b[j] == b'\\' && q != b'`' { 2 } else { 1 };
        }
        (j < b.len()).then_some(j + 1)
    };
    let mut values = vec![];
    while i < b.len() && b[i] != b'}' {
        if matches!(b[i], b' ' | b'\t' | b'\n' | b'\r' | b',') {
            i += 1;
            continue;
        }
        i = if matches!(b[i], b'"' | b'\'' | b'`') {
            match quoted(i) {
                Some(end) => end,
                None => return values,
            }
        } else {
            i + text[i..]
                .find(['=', '!', '}', ',', ' '])
                .unwrap_or(text.len() - i)
        };
        while i < b.len() && b[i].is_ascii_whitespace() {
            i += 1
        }
        if !matches!(b.get(i), Some(b'=' | b'!')) {
            continue;
        }
        i += if matches!(b.get(i + 1), Some(b'=' | b'~')) {
            2
        } else {
            1
        };
        while i < b.len() && b[i].is_ascii_whitespace() {
            i += 1
        }
        let Some(end) = quoted(i) else {
            return values;
        };
        values.push(unquote(&text[i..end]));
        i = end
    }
    values
}

/// The marks of a query Go's parser accepts, `None` when it does not or the tree has nodes
/// promql-parser has no counterpart for.
pub fn marks(query: &str) -> Option<Vec<Mark>> {
    fn walk(n: &Node, q: &str, out: &mut Vec<Mark>) -> Option<()> {
        let text = |(a, b): Range| q.get(a as usize..b as usize);
        match n {
            Node::Number { range, .. } => out.push(Mark::Number(text(*range)?.to_owned())),
            Node::Str { range } => out.push(Mark::Str(unquote(text(*range)?))),
            Node::Vector(v) => out.push(Mark::Selector(matcher_values(text(v.range)?))),
            Node::Matrix { selector, .. } => match selector.as_ref() {
                Node::Vector(v) => out.push(Mark::Selector(matcher_values(text(v.range)?))),
                _ => return None,
            },
            Node::Subquery { expr, .. } | Node::Paren { expr, .. } => {
                out.push(Mark::Node);
                walk(expr, q, out)?
            }
            Node::Call { args, .. } => {
                out.push(Mark::Node);
                for a in args {
                    walk(a, q, out)?
                }
            }
            Node::Aggregate { param, expr, .. } => {
                out.push(Mark::Node);
                for n in [param, expr].into_iter().flatten() {
                    walk(n, q, out)?
                }
            }
            Node::Binary(b) => {
                out.push(Mark::Node);
                for n in [&b.lhs, &b.rhs].into_iter().flatten() {
                    walk(n, q, out)?
                }
            }
            Node::Unary { expr, start } => {
                out.push(Mark::Unary(*q.as_bytes().get(*start as usize)?));
                walk(expr, q, out)?
            }
            Node::Duration { .. } | Node::List(_) => return None,
        }
        Some(())
    }
    deep(|| {
        let mut p = Parser::new(query, START_EXPRESSION);
        p.run().ok()?;
        let mut node = p.result.take()?;
        if !p.errors.is_empty() {
            return None;
        }
        p.check(&mut node);
        if !p.errors.is_empty() {
            return None;
        }
        let mut out = vec![];
        walk(&node, query, &mut out)?;
        Some(out)
    })
}

// Go's parser.ParseMetricSelector.
pub fn selector_matchers(query: &str) -> Result<Vec<Matcher>, String> {
    deep(|| {
        let mut p = Parser::new(query, START_METRIC_SELECTOR);
        if p.run().is_err() {
            return Err("unexpected error".to_string());
        }
        if let Some(e) = p.first_error() {
            return Err(e);
        }
        match p.result.take() {
            Some(Node::Vector(s)) => Ok(s.matchers),
            Some(_) => Err("unexpected error".to_string()),
            None => Ok(vec![]),
        }
    })
}
