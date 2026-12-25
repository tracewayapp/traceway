//! Parses PromQL. promql-parser does it, and this adds what it does not read: the `anchored` and
//! `smoothed` modifiers and regular expressions in RE2 syntax.

use std::{
    any::Any,
    fmt,
    sync::{Arc, LazyLock},
    time::Duration,
    vec,
};

use promql_parser::{
    label::{MatchOp, Matcher, Matchers},
    parser::{
        self, AggregateExpr, Expr, Extension, MatrixSelector, VectorSelector, ast::ExtensionExpr,
        value::ValueType,
    },
    util::{parse_duration, parse_str_radix, unquote_string},
};
use regex::{Captures, Regex};

use super::{re2, size, tree::children_mut};
use crate::{
    error::{Result, err, invalid},
    unwind::tick,
};

/// A quoted string or a comment, in which nothing else is looked for.
const SKIPPED: &str = r##""(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|`[^`]*`|#[^\n]*"##;

/// A range selector whose range begins and ends with a sample of its own, made of the samples
/// around its bounds.
#[derive(Clone)]
pub struct Extended {
    pub selector: MatrixSelector,
    /// Whether the samples at the bounds are interpolated (`smoothed`) or the last ones before them
    /// (`anchored`).
    pub smooth: bool,
}

impl fmt::Debug for Extended {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} {}", self.selector, self.name())
    }
}

impl ExtensionExpr for Extended {
    fn as_any(&self) -> &dyn Any {
        self
    }

    fn name(&self) -> &str {
        if self.smooth { "smoothed" } else { "anchored" }
    }

    fn value_type(&self) -> ValueType {
        ValueType::Matrix
    }

    fn children(&self) -> &[Expr] {
        &[]
    }

    fn with_new_children(&self, _: Vec<Expr>) -> Arc<dyn ExtensionExpr> {
        Arc::new(self.clone())
    }
}

impl Extended {
    pub fn into_expr(self) -> Expr {
        Expr::Extension(Extension {
            expr: Arc::new(self),
        })
    }
}

pub fn extended(expr: &Expr) -> Option<&Extended> {
    match expr {
        Expr::Extension(extension) => extension.expr.as_any().downcast_ref(),
        _ => None,
    }
}

/// The expression as `write` writes it, with its extended ranges the way a query says them.
pub fn text(expr: &Expr, write: fn(&Expr) -> String) -> String {
    static EXTENDED: LazyLock<Regex> = LazyLock::new(|| {
        let selector = format!(r#"(?:{SKIPPED}|[^"'`#])*?"#);
        let extended = format!(r"Extension \{{ expr: ({selector} (?:smoothed|anchored)) \}}");
        Regex::new(&format!("{SKIPPED}|{extended}")).unwrap()
    });
    let written = write(expr);
    let restored = EXTENDED.replace_all(&written, |found: &Captures| {
        found
            .get(1)
            .unwrap_or_else(|| found.get_match())
            .as_str()
            .to_owned()
    });
    restored.into_owned()
}

/// The selector an expression is, alone or with a range.
pub fn selector_of(expr: &Expr) -> Option<&VectorSelector> {
    match expr {
        Expr::VectorSelector(selector) => Some(selector),
        Expr::MatrixSelector(matrix) => Some(&matrix.vs),
        _ => extended(expr).map(|extended| &extended.selector.vs),
    }
}

/// The matchers of a selector, with the metric it names as one of them.
pub fn matchers(selector: &VectorSelector) -> Vec<Matcher> {
    let name = selector.name.iter();
    name.map(|name| Matcher::new(MatchOp::Equal, "__name__", name))
        .chain(selector.matchers.matchers.iter().cloned())
        .collect()
}

pub fn parse_selector(text: &str) -> Result<Vec<Matcher>> {
    match parse(text)? {
        Expr::VectorSelector(selector) => Ok(matchers(&selector)),
        _ => Err(err(
            400,
            "expected a metric selector such as up{job=\"api\"}",
        )),
    }
}

pub fn parse(query: &str) -> Result<Expr> {
    size::check(query)?;
    let (query, modes) = without_modes(query);
    check_durations(&query)?;
    let (query, patterns) = without_patterns(&query);
    let mut expr = tick(|| parser::parse(&query))
        .ok_or_else(|| err(400, "the query cannot be read"))?
        .map_err(|e| err(400, &e))?;
    let modes = modes.into_iter();
    Restore { modes, patterns }.restore(&mut expr)?;
    Ok(expr)
}

/// Blanks out `anchored` and `smoothed`, and returns for each range selector in order whether it has
/// one of them and whether that is `smoothed`.
fn without_modes(query: &str) -> (String, Vec<Option<bool>>) {
    static RANGE: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(&format!(
            r"(?i){SKIPPED}|\[[^\]:]*\](?:\s*offset\s+[-+]?\s*\w+|\s*@\s*(?:(?:start|end)\s*\(\s*\)|[-+]?\s*[\w.]+))*(?:\s*\b(anchored|smoothed)\b)?"
        ))
        .unwrap()
    });
    let mut blanked = query.to_owned();
    let mut modes = vec![];
    for range in RANGE.captures_iter(query) {
        if range[0].starts_with('[') {
            modes.push(range.get(1).map(|mode| {
                blanked.replace_range(mode.range(), &" ".repeat(mode.len()));
                mode.as_str().eq_ignore_ascii_case("smoothed")
            }));
        }
    }
    (blanked, modes)
}

/// Refuses ranges and steps under a millisecond, and durations longer than nanoseconds can count.
/// promql-parser panics on the longest ones that are written as a number, and on an `x` that does not
/// come from one in hexadecimal.
fn check_durations(query: &str) -> Result<()> {
    static DURATIONS: LazyLock<Regex> = LazyLock::new(|| {
        let gap = r"(?:\s|#[^\n]*\n)*";
        let duration = r"[0-9._]+e[-+]?[0-9_]+|[\w.]+";
        let range = format!(r"\[{gap}({duration})?{gap}(?::{gap}({duration})?)?");
        let offset = format!(r"\boffset\b{gap}[-+]?{gap}(?<offset>{duration})");
        Regex::new(&format!("(?i){SKIPPED}|{range}|{offset}")).unwrap()
    });
    let longest = Duration::from_nanos(i64::MAX as u64).as_secs_f64();
    for found in DURATIONS.captures_iter(query) {
        let shortest = if found.name("offset").is_some() {
            0.
        } else {
            0.001
        };
        for duration in found.iter().skip(1).flatten() {
            let text = duration.as_str();
            let digits = text.to_ascii_lowercase();
            if digits.contains('x') && !digits.starts_with("0x") {
                return Err(err(400, &format!("invalid duration {text:?}")));
            }
            let seconds = match parse_str_radix(text) {
                Ok(seconds) => seconds,
                Err(_) => match parse_duration(text) {
                    Ok(duration) => duration.as_secs_f64(),
                    // The parser says what is wrong with it.
                    Err(_) => continue,
                },
            };
            if !(shortest..=longest).contains(&seconds) {
                return Err(err(400, &format!("invalid duration {text:?}")));
            }
        }
    }
    Ok(())
}

/// Puts a number in the place of each regular expression, and returns the expressions by number.
/// promql-parser would read them in the syntax of the regex crate. A number that stands for an
/// expression which matches the empty string can be empty too: a selector must have a matcher that
/// does not.
fn without_patterns(query: &str) -> (String, Vec<String>) {
    static PATTERN: LazyLock<Regex> = LazyLock::new(|| {
        let string = SKIPPED
            .rsplit_once('|')
            .map_or(SKIPPED, |(string, _)| string);
        Regex::new(&format!(r"([=!]~(?:\s|#[^\n]*\n)*)({string})|{SKIPPED}")).unwrap()
    });
    let mut patterns = vec![];
    let query = PATTERN.replace_all(query, |found: &Captures| {
        let Some(op) = found.get(1) else {
            return found[0].to_owned();
        };
        // The parser says what is wrong with a string that cannot be read.
        let Ok(pattern) = unquote_string(&found[2]) else {
            return found[0].to_owned();
        };
        let or_empty = if re2::matcher(&pattern).is_ok_and(|regex| regex.is_match("")) {
            "|"
        } else {
            ""
        };
        patterns.push(pattern);
        format!("{}\"{}{or_empty}\"", op.as_str(), patterns.len() - 1)
    });
    (query.into_owned(), patterns)
}

/// Puts back what was taken out of the query, in the order it stood in.
struct Restore {
    modes: vec::IntoIter<Option<bool>>,
    patterns: Vec<String>,
}

impl Restore {
    fn restore(&mut self, expr: &mut Expr) -> Result<()> {
        refuse_experiments(expr)?;
        match expr {
            Expr::VectorSelector(selector) => self.matchers(&mut selector.matchers)?,
            Expr::MatrixSelector(selector) => {
                self.matchers(&mut selector.vs.matchers)?;
                if let Some(smooth) = self.modes.next().flatten() {
                    let selector = selector.clone();
                    *expr = Extended { selector, smooth }.into_expr();
                }
            }
            // A parameter stands before the expression it belongs to.
            Expr::Aggregate(AggregateExpr { expr, param, .. }) => {
                if let Some(param) = param {
                    self.restore(param)?;
                }
                self.restore(expr)?;
            }
            _ => {
                for child in children_mut(expr) {
                    self.restore(child)?;
                }
            }
        }
        Ok(())
    }

    fn matchers(&self, matchers: &mut Matchers) -> Result<()> {
        let alternatives = matchers.or_matchers.iter_mut().flatten();
        for matcher in matchers.matchers.iter_mut().chain(alternatives) {
            if let MatchOp::Re(regex) | MatchOp::NotRe(regex) = &mut matcher.op {
                let number: Option<usize> = matcher.value.trim_end_matches('|').parse().ok();
                let pattern = number.and_then(|number| self.patterns.get(number));
                matcher.value = pattern.ok_or_else(invalid)?.clone();
                *regex = re2::matcher(&matcher.value).map_err(|e| err(400, &e))?;
            }
        }
        Ok(())
    }
}

/// Refuses what Prometheus only has behind a feature flag.
fn refuse_experiments(expr: &Expr) -> Result<()> {
    let reason = match expr {
        Expr::Aggregate(aggregate)
            if matches!(aggregate.op.to_string().as_str(), "limitk" | "limit_ratio") =>
        {
            format!("the aggregation {} is not enabled", aggregate.op)
        }
        Expr::Call(call) if call.func.experimental => {
            format!("function \"{}\" is not enabled", call.func.name)
        }
        Expr::Binary(binary)
            if binary.modifier.as_ref().is_some_and(|modifier| {
                modifier.fill_values.lhs.is_some() || modifier.fill_values.rhs.is_some()
            }) =>
        {
            "vector matching fill modifiers are not enabled".into()
        }
        _ => return Ok(()),
    };
    Err(err(400, &reason))
}

#[cfg(test)]
mod tests {
    use promql_parser::parser::Expr;

    use super::{extended, parse, text};

    #[test]
    fn what_the_parser_does_not_read_is_put_back() {
        let query = r#"a{x=~"[a[b]", y!~ # "no" =~ "no"
            '\\Qx.\\E|\\101',z="=~ '['"} * on(k) rate(b{`w`=~`[a&&b]{`}[5m] smoothed)"#;
        let expr = parse(query).unwrap();
        let Expr::Binary(b) = &expr else {
            panic!("{expr:?}")
        };
        let Expr::VectorSelector(left) = &*b.lhs else {
            panic!("{expr:?}")
        };
        let [x, y, z] = &left.matchers.matchers[..] else {
            panic!("{expr:?}")
        };
        assert_eq!(
            (x.value.as_str(), x.is_match("["), x.is_match("c")),
            ("[a[b]", true, false)
        );
        assert_eq!(y.value, r"\Qx.\E|\101");
        assert!(!y.is_match("x.") && !y.is_match("A") && y.is_match("xy"));
        assert_eq!(z.value, "=~ '['");
        let Expr::Call(rate) = &*b.rhs else {
            panic!("{expr:?}")
        };
        let right = extended(&rate.args.args[0]).unwrap();
        let w = &right.selector.vs.matchers.matchers[0];
        assert!(w.is_match("&{") && w.is_match("a{") && !w.is_match("c{"));
        assert_eq!(
            parse(r#"a{x=~"(b"}"#).unwrap_err().message(),
            "invalid regular expression \"(b\": unclosed group"
        );
    }

    #[test]
    fn durations_must_be_times() {
        for query in [
            "rate(a[1e20])",
            "a offset 1e20",
            "a offset -nan",
            "a offset # c\n inf",
            "max_over_time(a[5m:1e20])",
            "max_over_time(a[ 1e400 : 5m])",
            "a[4294967295y]",
            "a[0.0001] smoothed",
            "a[5m:0]",
        ] {
            assert_eq!(parse(query).unwrap_err().status(), 400, "{query}");
        }
        for query in [
            "a[1e2]",
            "a[0.001]",
            "a offset 0",
            "a offset -5m",
            "a:b1 / 1e20",
            r#"a{b="[1e20]"}"#,
        ] {
            assert!(parse(query).is_ok(), "{query}");
        }
    }

    #[test]
    fn an_extended_range_is_written_as_it_was() {
        let query = r#"rate(a{b=" smoothed }"}[5m] smoothed) + rate(c[1m] anchored)"#;
        assert_eq!(text(&parse(query).unwrap(), Expr::to_string), query);
        assert_eq!(text(&parse(query).unwrap(), Expr::prettify), query);
    }
}
