//! The templates of `line_format` and `label_format`: text with `{{ actions }}`, in the syntax Loki's
//! users know from Go's text/template. An action shows a label, a constant or what a function makes of
//! them, and `if` shows a part of the text or another.

mod functions;
mod parse;

use functions::Function;
use functions::Value;

use super::line::Line;

/// The most one template may write, since a function can make a short line many times as long.
const MAX_BYTES: usize = 64 << 10;

#[derive(Debug)]
pub struct Template {
    parts: Vec<Part>,
    /// Whether what it writes can hold text of the line.
    pub reads_line: bool,
}

#[derive(Debug)]
enum Part {
    Text(String),
    Action(Pipeline),
    If {
        condition: Pipeline,
        then: Vec<Part>,
        otherwise: Vec<Part>,
    },
}

/// Calls that each take what the one before them returned as their last argument.
#[derive(Debug)]
struct Pipeline {
    first: Term,
    rest: Vec<Call>,
}

#[derive(Debug)]
enum Term {
    Label(String),
    Constant(Value),
    Call(Call),
    Nested(Box<Pipeline>),
}

#[derive(Debug)]
struct Call {
    name: String,
    function: Function,
    args: Vec<Term>,
}

impl Template {
    pub fn parse(text: &str) -> Result<Self, String> {
        Ok(Self {
            parts: parse::parse(text)?,
            reads_line: text.contains("__line__"),
        })
    }

    pub fn render(&self, line: &Line) -> Result<String, String> {
        let mut out = String::new();
        write(&self.parts, line, &mut out)?;
        Ok(out)
    }
}

fn write(parts: &[Part], line: &Line, out: &mut String) -> Result<(), String> {
    for part in parts {
        match part {
            Part::Text(text) => append(out, text)?,
            Part::Action(pipeline) => append(out, &pipeline.value(line)?.to_string())?,
            Part::If {
                condition,
                then,
                otherwise,
            } => {
                let holds = condition.value(line)?.is_truthy();
                write(if holds { then } else { otherwise }, line, out)?;
            }
        }
    }
    Ok(())
}

fn append(out: &mut String, text: &str) -> Result<(), String> {
    if out.len() + text.len() > MAX_BYTES {
        return Err(too_long());
    }
    out.push_str(text);
    Ok(())
}

impl Pipeline {
    fn value(&self, line: &Line) -> Result<Value, String> {
        let first = self.first.value(line)?;
        self.rest
            .iter()
            .try_fold(first, |value, call| call.value(line, Some(value)))
    }
}

impl Term {
    fn value(&self, line: &Line) -> Result<Value, String> {
        match self {
            Self::Label(name) => Ok(Value::Text(line.get(name).to_owned())),
            Self::Constant(value) => Ok(value.clone()),
            Self::Call(call) => call.value(line, None),
            Self::Nested(pipeline) => pipeline.value(line),
        }
    }
}

fn too_long() -> String {
    format!("the result has more than {MAX_BYTES} bytes")
}

impl Call {
    fn value(&self, line: &Line, last: Option<Value>) -> Result<Value, String> {
        let mut args = vec![];
        let mut left = MAX_BYTES;
        for arg in &self.args {
            let value = arg.value(line)?;
            // One value can be an argument many times.
            left = left
                .checked_sub(value.len())
                .ok_or_else(|| format!("the arguments of {} are too long", self.name))?;
            args.push(value);
        }
        args.extend(last);
        let value = (self.function)(line, &args).map_err(|e| format!("{}: {e}", self.name))?;
        if value.len() > MAX_BYTES {
            return Err(too_long());
        }
        Ok(value)
    }
}

#[cfg(test)]
mod tests;
