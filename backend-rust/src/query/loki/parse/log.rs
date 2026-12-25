//! Log queries: the stream selector and the stages of the pipeline.

use std::sync::LazyLock;

use promql_parser::label::{MatchOp, Matcher};
use regex::Regex;

use super::{Parser, unexpected};
use crate::{
    error::{Error, Result},
    query::{
        is_label_name,
        lexical::{quoted, refused},
        loki::{
            ast::{Key, LabelItem, LabelSource, LineFilter, LineTest, LogQuery, Stage, Unit},
            lex::{Token, Word, unknown_variable},
            line::is_reserved,
            pattern::Pattern,
            template::Template,
        },
        re2,
    },
};

const COMPARISONS: [&str; 9] = ["=", "!=", "=~", "!~", "==", ">", ">=", "<", "<="];
const STAGES: [&str; 11] = [
    "json",
    "logfmt",
    "unpack",
    "regexp",
    "pattern",
    "decolorize",
    "line_format",
    "label_format",
    "drop",
    "keep",
    "unwrap",
];

/// Turns a refusal of what stands at a word into one that says where that is.
fn at(token: &Token<'_>, what: &str) -> impl Fn(String) -> Error {
    move |reason| {
        let what = if what.is_empty() {
            String::new()
        } else {
            format!("{what}: ")
        };
        refused(token.start, format!("{what}{reason}"))
    }
}

fn label_name(name: &str, token: &Token<'_>) -> Result<String> {
    if is_label_name(name) {
        Ok(name.to_owned())
    } else {
        Err(refused(token.start, format!("invalid label name {name:?}")))
    }
}

pub(super) fn is_comparison(token: &Token<'_>) -> bool {
    matches!(token.word, Word::Sign(sign) if COMPARISONS.contains(&sign))
}

impl<'a> Parser<'a> {
    /// A query that is a log query to its end.
    pub(super) fn whole_log(&mut self) -> Result<LogQuery> {
        let query = self.log(false)?;
        let token = self.peek();
        if token.word != Word::End {
            return Err(refused(
                token.start,
                format!("unexpected {} after the log query", token.word),
            ));
        }
        Ok(query)
    }

    /// A log query, in parentheses or not. In a range aggregation it may unwrap a label.
    pub(super) fn log(&mut self, in_range: bool) -> Result<LogQuery> {
        if self.eat("(") {
            let query = self.log(in_range)?;
            self.expect(")")?;
            return Ok(query);
        }
        let selector = self.selector()?;
        let mut stages = vec![];
        let mut unwrapped = false;
        loop {
            let token = self.peek();
            let Word::Sign(sign) = token.word else { break };
            let stage = match sign {
                "|=" | "|~" | "|>" | "!=" | "!~" | "!>" => {
                    self.next();
                    Stage::Line(self.line_filter(sign)?)
                }
                "|" => {
                    self.next();
                    self.stage()?
                }
                _ => break,
            };
            if unwrapped && !matches!(stage, Stage::Labels(_)) {
                return Err(refused(token.start, "only label filters may follow unwrap"));
            }
            if matches!(stage, Stage::Unwrap { .. }) {
                if !in_range {
                    return Err(refused(
                        token.start,
                        "unwrap can only be used inside a range aggregation such as sum_over_time",
                    ));
                }
                unwrapped = true;
            }
            stages.push(stage);
        }
        Ok(LogQuery { selector, stages })
    }

    fn selector(&mut self) -> Result<Vec<Matcher>> {
        let open = self.expect("{")?;
        let mut matchers = vec![];
        while !self.eat("}") {
            matchers.push(self.matcher()?);
            if !self.eat(",") && !self.peek().is("}") {
                return Err(unexpected(
                    "\",\" or \"}\" in the stream selector",
                    self.peek(),
                ));
            }
        }
        if matchers.is_empty() {
            return Err(refused(
                open.start,
                "a stream selector needs at least one label matcher",
            ));
        }
        if matchers.iter().all(|matcher| matcher.is_match("")) {
            return Err(refused(
                open.start,
                "a stream selector needs a matcher that does not match an empty value: app=~\".+\" is one, app=~\".*\" is not",
            ));
        }
        Ok(matchers)
    }

    fn matcher(&mut self) -> Result<Matcher> {
        let token = self.next();
        match &token.word {
            Word::Name(name) => self.matcher_of(name),
            Word::Text(name) => self.matcher_of(name),
            _ => Err(unexpected("a label name", token)),
        }
    }

    /// The operator and the value of a matcher of the label.
    pub(super) fn matcher_of(&mut self, label: &str) -> Result<Matcher> {
        let sign = self.next();
        let Word::Sign(op @ ("=" | "!=" | "=~" | "!~")) = sign.word else {
            return Err(unexpected(&format!("=, !=, =~ or !~ after {label}"), sign));
        };
        let (value, token) = self.value("the label value")?;
        let regex = || re2::matcher(value).map_err(at(token, ""));
        let op = match op {
            "=" => MatchOp::Equal,
            "!=" => MatchOp::NotEqual,
            "=~" => MatchOp::Re(regex()?),
            _ => MatchOp::NotRe(regex()?),
        };
        Ok(Matcher::new(op, label, value))
    }

    /// A string to compare with. A dashboard's must not name a variable nothing replaced, while a
    /// template or a pattern has uses of its own for `$`.
    pub(super) fn value(&mut self, what: &str) -> Result<(&'a str, &'a Token<'a>)> {
        static VARIABLE: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"\$\{?[A-Za-z_]\w*|\[\[[A-Za-z_]\w*").unwrap());
        let (text, token) = self.text(what)?;
        if self.dashboard
            && let Some(variable) = VARIABLE.find(text)
        {
            return Err(refused(token.start, unknown_variable(variable.as_str())));
        }
        Ok((text, token))
    }

    fn line_filter(&mut self, sign: &str) -> Result<LineFilter> {
        let mut any = vec![];
        loop {
            if self.peek().is_name("ip") {
                return Err(refused(
                    self.peek().start,
                    "the ip() line filter is not supported",
                ));
            }
            let (text, token) = self.value("the line filter")?;
            any.push(match &sign[1..] {
                "~" => LineTest::Regex(re2::compile(text).map_err(at(token, ""))?),
                ">" => {
                    let what = format!("invalid pattern {text:?}");
                    LineTest::Pattern(Pattern::parse(text).map_err(at(token, &what))?)
                }
                _ => LineTest::Contains(text.to_owned()),
            });
            if !self.eat_name("or") {
                let keep = sign.starts_with('|');
                return Ok(LineFilter { keep, any });
            }
        }
    }

    /// Whether a label filter comes next, whose label may have the name of a stage.
    pub(super) fn at_comparison(&self) -> bool {
        matches!(self.peek().word, Word::Name(_)) && is_comparison(self.peek_at(1))
    }

    fn stage(&mut self) -> Result<Stage> {
        let keyword = match self.peek().word {
            Word::Name(name) if STAGES.contains(&name) && !self.at_comparison() => name,
            _ => return self.label_filter().map(Stage::Labels),
        };
        self.next();
        Ok(match keyword {
            "json" => Stage::Json(self.fields(json_path)?),
            "logfmt" => self.logfmt()?,
            "unpack" => Stage::Unpack,
            "regexp" => self.regexp()?,
            "pattern" => {
                let (text, token) = self.text("pattern")?;
                let what = format!("invalid pattern {text:?}");
                let pattern = Pattern::parse(text).map_err(at(token, &what))?;
                if pattern.names().next().is_none() {
                    return Err(at(token, &what)("it captures nothing".into()));
                }
                Stage::Pattern(pattern)
            }
            "decolorize" => Stage::Decolorize,
            "line_format" => Stage::LineFormat(self.template("line_format")?),
            "label_format" => Stage::LabelFormat(self.label_format()?),
            "drop" => Stage::Drop(self.label_items(keyword)?),
            "keep" => Stage::Keep(self.label_items(keyword)?),
            _ => self.unwrap()?,
        })
    }

    fn regexp(&mut self) -> Result<Stage> {
        let (text, token) = self.text("regexp")?;
        let regex = re2::compile(text).map_err(at(token, ""))?;
        let mut names = regex.capture_names().flatten().peekable();
        if names.peek().is_none() {
            return Err(refused(
                token.start,
                format!("the regular expression {text:?} has no named capture group"),
            ));
        }
        for name in names {
            label_name(name, token)?;
        }
        Ok(Stage::Regexp(regex))
    }

    fn logfmt(&mut self) -> Result<Stage> {
        let (mut strict, mut keep_empty) = (false, false);
        while self.peek().is("-") && self.peek_at(1).is("-") {
            self.at += 2;
            let (flag, token) = self.name("a flag of logfmt")?;
            match flag {
                "strict" => strict = true,
                "keep" if self.eat("-") && self.eat_name("empty") => keep_empty = true,
                _ => {
                    return Err(refused(
                        token.start,
                        "logfmt has the flags --strict and --keep-empty",
                    ));
                }
            }
        }
        Ok(Stage::Logfmt {
            strict,
            keep_empty,
            fields: self.fields(|name| Ok(name.to_owned()))?,
        })
    }

    /// The labels a parser stage names, each with the field it reads: `status, ua="agent"`. A name
    /// alone reads the field of that name.
    fn fields<T>(
        &mut self,
        read: fn(&str) -> std::result::Result<T, String>,
    ) -> Result<Vec<(String, T)>> {
        let mut fields = vec![];
        while let Word::Name(name) = self.peek().word {
            let named = self.peek_at(1).is("=") && matches!(self.peek_at(2).word, Word::Text(_));
            if !named && self.at_comparison() {
                break;
            }
            let token = self.next();
            let label = label_name(name, token)?;
            let field = if self.eat("=") {
                self.text("the field to extract")?.0
            } else {
                name
            };
            let what = format!("invalid expression {field:?}");
            fields.push((label, read(field).map_err(at(token, &what))?));
            if !self.eat(",") {
                break;
            }
        }
        Ok(fields)
    }

    fn template(&mut self, stage: &str) -> Result<Template> {
        let (text, token) = self.text(stage)?;
        Template::parse(text).map_err(at(token, &format!("invalid {stage} template")))
    }

    fn label_format(&mut self) -> Result<Vec<(String, LabelSource)>> {
        let mut assignments: Vec<(String, LabelSource)> = vec![];
        loop {
            let (name, token) = self.name("a label name")?;
            let label = label_name(name, token)?;
            if is_reserved(name) {
                return Err(refused(token.start, format!("{name} cannot be set")));
            }
            if assignments.iter().any(|(seen, _)| *seen == label) {
                return Err(refused(
                    token.start,
                    format!("label_format sets {name} more than once"),
                ));
            }
            self.expect("=")?;
            let source = match self.peek().word {
                Word::Text(_) => LabelSource::Template(self.template("label_format")?),
                _ => {
                    let (source, _) = self.name("a label name or a template")?;
                    LabelSource::Label(source.to_owned())
                }
            };
            assignments.push((label, source));
            if !self.eat(",") {
                return Ok(assignments);
            }
        }
    }

    fn label_items(&mut self, stage: &str) -> Result<Vec<LabelItem>> {
        let mut items = vec![];
        loop {
            let (name, _) = self.name(&format!("a label name for {stage}"))?;
            let matcher = if is_comparison(self.peek()) {
                Some(self.matcher_of(name)?)
            } else {
                None
            };
            let name = name.to_owned();
            items.push(LabelItem { name, matcher });
            if !self.eat(",") {
                return Ok(items);
            }
        }
    }

    fn unwrap(&mut self) -> Result<Stage> {
        let (name, _) = self.name("the label to unwrap")?;
        let unit = match name {
            "duration" | "duration_seconds" => Unit::Duration,
            "bytes" => Unit::Bytes,
            _ => Unit::Number,
        };
        if matches!(unit, Unit::Number) || !self.eat("(") {
            return Ok(Stage::Unwrap {
                label: name.to_owned(),
                unit: Unit::Number,
            });
        }
        let (label, _) = self.name("the label to unwrap")?;
        self.expect(")")?;
        let label = label.to_owned();
        Ok(Stage::Unwrap { label, unit })
    }
}

/// Reads the expression of a JSON field: names joined by dots, `["quoted names"]` and `[indexes]`.
fn json_path(expression: &str) -> std::result::Result<Vec<Key>, String> {
    let mut path = vec![];
    let mut rest = expression;
    while !rest.is_empty() {
        if let Some(after) = rest.strip_prefix('.') {
            rest = after;
        } else if let Some(inner) = rest.strip_prefix('[') {
            let (key, after) = if inner.starts_with('"') {
                let (name, length) = quoted(inner)?;
                (Key::Field(name), &inner[length..])
            } else {
                let end = inner.find(']').ok_or("unclosed [")?;
                let index = inner[..end].parse();
                let index = index.map_err(|_| format!("invalid index [{}]", &inner[..end]))?;
                (Key::Item(index), &inner[end..])
            };
            path.push(key);
            rest = after.strip_prefix(']').ok_or("unclosed [")?;
        } else {
            let (name, after) = rest.split_at(rest.find(['.', '[']).unwrap_or(rest.len()));
            path.push(Key::Field(name.to_owned()));
            rest = after;
        }
    }
    if path.is_empty() {
        return Err("it names no field".into());
    }
    Ok(path)
}

#[cfg(test)]
mod tests {
    use super::{Key, json_path};

    #[test]
    fn json_paths() {
        let field = |name: &str| Key::Field(name.to_owned());
        assert_eq!(
            json_path(r#"a.b[0]["User-Agent"].c d"#).unwrap(),
            [
                field("a"),
                field("b"),
                Key::Item(0),
                field("User-Agent"),
                field("c d")
            ]
        );
        for bad in ["", ".", "a[", "a[x]", "a[-1]", r#"a["b"#, r#"a["b""#] {
            assert!(json_path(bad).is_err(), "{bad}");
        }
    }
}
