//! Reads a template.

use super::{
    Call, Part, Pipeline, Term,
    functions::{self, Value},
};
use crate::query::loki::lex::quoted;

/// How deep parentheses and `if` may nest, since each level takes stack to read and to render.
const MAX_DEPTH: usize = 100;
const SPACES: [char; 4] = [' ', '\t', '\r', '\n'];

pub fn parse(text: &str) -> Result<Vec<Part>, String> {
    let mut parser = Parser {
        text,
        rest: text,
        depth: 0,
    };
    let (parts, stop) = parser
        .parts()
        .map_err(|e| format!("line {}: {e}", parser.line()))?;
    match stop {
        Stop::Text => Ok(parts),
        Stop::Else(_) => Err(format!("line {}: else without an if", parser.line())),
        Stop::End => Err(format!("line {}: end without an if", parser.line())),
    }
}

struct Parser<'a> {
    text: &'a str,
    rest: &'a str,
    depth: usize,
}

/// What a run of parts ends with. An `else if` carries its condition.
enum Stop {
    Text,
    End,
    Else(Option<Pipeline>),
}

enum Word<'a> {
    Name(&'a str),
    Label(&'a str),
    Constant(Value),
    Pipe,
    Open,
    Close,
}

impl<'a> Parser<'a> {
    fn line(&self) -> usize {
        let read = self.text.len() - self.rest.len();
        self.text[..read].matches('\n').count() + 1
    }

    /// Reads up to the end of the text, or of the branch of an `if`.
    fn parts(&mut self) -> Result<(Vec<Part>, Stop), String> {
        let mut parts = vec![];
        while let Some((before, inner)) = self.rest.split_once("{{") {
            self.rest = inner;
            let trimmed = inner
                .strip_prefix('-')
                .filter(|after| after.starts_with(SPACES));
            let before = match trimmed {
                Some(_) => before.trim_end_matches(SPACES),
                None => before,
            };
            if !before.is_empty() {
                parts.push(Part::Text(before.to_owned()));
            }
            self.rest = trimmed.unwrap_or(inner);
            if self.comment()? {
                continue;
            }
            let words = self.words()?;
            parts.push(match &words[..] {
                [Word::Name("if"), condition @ ..] => {
                    let condition = self.pipeline(condition)?;
                    self.branches(condition)?
                }
                [Word::Name("else"), Word::Name("if"), condition @ ..] => {
                    let condition = self.pipeline(condition)?;
                    return Ok((parts, Stop::Else(Some(condition))));
                }
                [Word::Name("else")] => return Ok((parts, Stop::Else(None))),
                [Word::Name("end")] => return Ok((parts, Stop::End)),
                [
                    Word::Name(
                        name @ ("range" | "template" | "with" | "define" | "block" | "break"
                        | "continue"),
                    ),
                    ..,
                ] => return Err(format!("{name} is not supported")),
                words => Part::Action(self.pipeline(words)?),
            });
        }
        parts.push(Part::Text(std::mem::take(&mut self.rest).to_owned()));
        Ok((parts, Stop::Text))
    }

    fn branches(&mut self, condition: Pipeline) -> Result<Part, String> {
        self.deeper()?;
        let (then, stop) = self.parts()?;
        let otherwise = match stop {
            Stop::End => vec![],
            Stop::Else(Some(condition)) => vec![self.branches(condition)?],
            Stop::Else(None) => match self.parts()? {
                (parts, Stop::End) => parts,
                (_, Stop::Else(_)) => return Err("else after else".into()),
                (_, Stop::Text) => return Err("an if has no end".into()),
            },
            Stop::Text => return Err("an if has no end".into()),
        };
        self.depth -= 1;
        Ok(Part::If {
            condition,
            then,
            otherwise,
        })
    }

    fn deeper(&mut self) -> Result<(), String> {
        self.depth += 1;
        if self.depth > MAX_DEPTH {
            return Err(format!("more than {MAX_DEPTH} levels of nesting"));
        }
        Ok(())
    }

    /// Skips the action if it is a `/* comment */`.
    fn comment(&mut self) -> Result<bool, String> {
        let Some(comment) = self.rest.trim_start_matches(SPACES).strip_prefix("/*") else {
            return Ok(false);
        };
        let (_, after) = comment.split_once("*/").ok_or("unclosed comment")?;
        self.rest = after;
        if self.close() {
            Ok(true)
        } else {
            Err("a comment must be alone in its action".into())
        }
    }

    /// Takes the end of the action if it comes next.
    fn close(&mut self) -> bool {
        let inner = self.rest.trim_start_matches(SPACES);
        if let Some(after) = inner.strip_prefix("}}") {
            self.rest = after;
            return true;
        }
        let trims = inner.len() < self.rest.len();
        match inner.strip_prefix("-}}").filter(|_| trims) {
            Some(after) => {
                self.rest = after.trim_start_matches(SPACES);
                true
            }
            None => false,
        }
    }

    /// The words up to the end of the action.
    fn words(&mut self) -> Result<Vec<Word<'a>>, String> {
        let mut words = vec![];
        while !self.close() {
            self.rest = self.rest.trim_start_matches(SPACES);
            words.push(self.word()?);
        }
        Ok(words)
    }

    fn word(&mut self) -> Result<Word<'a>, String> {
        let rest = self.rest;
        let first = rest.chars().next().ok_or("unclosed action")?;
        let (word, length) = match first {
            '|' => (Word::Pipe, 1),
            '(' => (Word::Open, 1),
            ')' => (Word::Close, 1),
            '"' => {
                let (text, length) = quoted(rest)?;
                (Word::Constant(Value::Text(text)), length)
            }
            '`' => {
                let (text, _) = rest[1..].split_once('`').ok_or("unterminated raw string")?;
                let length = text.len() + 2;
                (Word::Constant(Value::Text(text.to_owned())), length)
            }
            '$' => return Err("variables are not supported".into()),
            _ => {
                let end = rest.find(|c| SPACES.contains(&c) || "|()\"`}".contains(c));
                let text = &rest[..end.unwrap_or(rest.len())];
                (bare(text)?, text.len())
            }
        };
        self.rest = &rest[length..];
        Ok(word)
    }

    fn pipeline(&mut self, mut words: &[Word<'a>]) -> Result<Pipeline, String> {
        let pipeline = self.terms(&mut words)?;
        if words.is_empty() {
            Ok(pipeline)
        } else {
            Err("a parenthesis closes nothing".into())
        }
    }

    /// Reads terms and calls up to the end or a closing parenthesis.
    fn terms(&mut self, words: &mut &[Word<'a>]) -> Result<Pipeline, String> {
        self.deeper()?;
        let first = match words {
            [Word::Name(name), after @ ..] => {
                *words = after;
                Term::Call(self.call(name, words)?)
            }
            _ => self.term(words)?,
        };
        let mut rest = vec![];
        while let [Word::Pipe, after @ ..] = words {
            let [Word::Name(name), after @ ..] = after else {
                return Err("a function must follow |".into());
            };
            *words = after;
            rest.push(self.call(name, words)?);
        }
        if !matches!(words, [] | [Word::Close, ..]) {
            return Err("only a function takes arguments".into());
        }
        self.depth -= 1;
        Ok(Pipeline { first, rest })
    }

    fn call(&mut self, name: &str, words: &mut &[Word<'a>]) -> Result<Call, String> {
        let function = functions::named(name)
            .ok_or_else(|| format!("there is no template function {name:?}"))?;
        let mut args = vec![];
        while !matches!(words, [] | [Word::Pipe | Word::Close, ..]) {
            args.push(self.term(words)?);
        }
        Ok(Call {
            name: name.to_owned(),
            function,
            args,
        })
    }

    fn term(&mut self, words: &mut &[Word<'a>]) -> Result<Term, String> {
        let Some((word, after)) = words.split_first() else {
            return Err("a value is missing".into());
        };
        *words = after;
        Ok(match word {
            Word::Label(name) => Term::Label((*name).to_owned()),
            Word::Constant(value) => Term::Constant(value.clone()),
            Word::Name(name) => Term::Call(self.call(name, &mut &[][..])?),
            Word::Open => {
                let inner = self.terms(words)?;
                let [Word::Close, after @ ..] = words else {
                    return Err("a parenthesis is not closed".into());
                };
                *words = after;
                Term::Nested(Box::new(inner))
            }
            Word::Pipe | Word::Close => return Err("a value is missing".into()),
        })
    }
}

/// A word without quotes: a label, a constant or the name of a function.
fn bare(text: &str) -> Result<Word<'_>, String> {
    if let Some(label) = text.strip_prefix('.')
        && !label.starts_with(|c: char| c.is_ascii_digit())
    {
        let is_name = |c: char| c == '_' || c.is_alphanumeric();
        return if !label.is_empty() && label.chars().all(is_name) {
            Ok(Word::Label(label))
        } else {
            Err(format!("{text:?} is not a label, such as .service_name"))
        };
    }
    if let Ok(number) = text.parse() {
        return Ok(Word::Constant(Value::Integer(number)));
    }
    if text.contains(|c: char| c.is_ascii_digit())
        && let Ok(number) = text.parse()
    {
        return Ok(Word::Constant(Value::Float(number)));
    }
    match text {
        "true" | "false" => Ok(Word::Constant(Value::Bool(text == "true"))),
        "" => Err("unexpected }".into()),
        _ if text.starts_with(|c: char| c == '_' || c.is_alphabetic()) => Ok(Word::Name(text)),
        _ => Err(format!("unexpected {text:?}")),
    }
}
