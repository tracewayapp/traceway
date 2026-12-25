//! Text: cutting, replacing, padding and encoding. The names in capitals take the text first, the
//! others last, so that it can come from a pipe.

use std::sync::LazyLock;

use base64::{DecodeError, Engine, engine::general_purpose::STANDARD};
use regex::Regex;
use url::form_urlencoded;

use super::{Function, Value, get, integer};
use crate::query::loki::template::{MAX_BYTES, append, functions::text, too_long};
use crate::query::re2;

/// The most a text is repeated, or characters are padded.
const MAX_WIDTH: i64 = 1000;

pub fn named(name: &str) -> Option<Function> {
    let function: Function = match name {
        "ToLower" | "lower" => |_, args| Ok(text(args, 0)?.to_lowercase().into()),
        "ToUpper" | "upper" => |_, args| Ok(text(args, 0)?.to_uppercase().into()),
        "TrimSpace" | "trim" => |_, args| Ok(text(args, 0)?.trim().into()),
        "Trim" => |_, args| cut(args, 0, 1, |text, set| text.trim_matches(set)),
        "trimAll" => |_, args| cut(args, 1, 0, |text, set| text.trim_matches(set)),
        "TrimLeft" => |_, args| cut(args, 0, 1, |text, set| text.trim_start_matches(set)),
        "TrimRight" => |_, args| cut(args, 0, 1, |text, set| text.trim_end_matches(set)),
        "TrimPrefix" => |_, args| without_prefix(&text(args, 0)?, &text(args, 1)?),
        "trimPrefix" => |_, args| without_prefix(&text(args, 1)?, &text(args, 0)?),
        "TrimSuffix" => |_, args| without_suffix(&text(args, 0)?, &text(args, 1)?),
        "trimSuffix" => |_, args| without_suffix(&text(args, 1)?, &text(args, 0)?),
        "title" => |_, args| Ok(title(&text(args, 0)?).into()),
        "len" => |_, args| Ok((text(args, 0)?.len() as i64).into()),
        "contains" => |_, args| Ok(text(args, 1)?.contains(&text(args, 0)?).into()),
        "hasPrefix" => |_, args| Ok(text(args, 1)?.starts_with(&text(args, 0)?).into()),
        "hasSuffix" => |_, args| Ok(text(args, 1)?.ends_with(&text(args, 0)?).into()),
        "trunc" => |_, args| Ok(truncated(&text(args, 1)?, integer(args, 0)?).into()),
        "substr" => |_, args| {
            let (from, to) = (integer(args, 0)?, integer(args, 1)?);
            Ok(part(&text(args, 2)?, from, to).into())
        },
        "alignLeft" => |_, args| aligned(args, false),
        "alignRight" => |_, args| aligned(args, true),
        "indent" => |_, args| indented(args).map(Value::from),
        "nindent" => |_, args| Ok(format!("\n{}", indented(args)?).into()),
        "repeat" => |_, args| {
            let (times, text) = (integer(args, 0)?.clamp(0, MAX_WIDTH), text(args, 1)?);
            if text.len() * times as usize > MAX_BYTES {
                return Err(too_long());
            }
            Ok(text.repeat(times as usize).into())
        },
        "Replace" => |_, args| {
            let most = usize::try_from(integer(args, 3)?).unwrap_or(usize::MAX);
            replaced(&text(args, 0)?, &text(args, 1)?, &text(args, 2)?, most)
        },
        "replace" => |_, args| {
            replaced(
                &text(args, 2)?,
                &text(args, 0)?,
                &text(args, 1)?,
                usize::MAX,
            )
        },
        "count" => |_, args| {
            let regex = re2::compile(&text(args, 0)?)?;
            Ok((regex.find_iter(&text(args, 1)?).count() as i64).into())
        },
        "regexReplaceAll" => |_, args| regex_replaced(args, false),
        "regexReplaceAllLiteral" => |_, args| regex_replaced(args, true),
        "print" => |_, args| joined(args, ""),
        "println" => |_, args| Ok(format!("{}\n", joined(args, " ")?).into()),
        "printf" => |_, args| printf(&text(args, 0)?, &args[1..]).map(Value::from),
        "urlencode" | "urlquery" => |_, args| Ok(url_encoded(&text(args, 0)?).into()),
        "urldecode" => |_, args| url_decoded(&text(args, 0)?).map(Value::from),
        "b64enc" => |_, args| Ok(STANDARD.encode(text(args, 0)?).into()),
        "b64dec" => |_, args| Ok(base64_decoded(&text(args, 0)?).into()),
        _ => return None,
    };
    Some(function)
}

/// Cuts any of the characters of `set` off the text.
fn cut(
    args: &[Value],
    of: usize,
    set: usize,
    trim: for<'a> fn(&'a str, &[char]) -> &'a str,
) -> Result<Value, String> {
    let set: Vec<char> = text(args, set)?.chars().collect();
    Ok(trim(&text(args, of)?, &set).into())
}

fn without_prefix(text: &str, prefix: &str) -> Result<Value, String> {
    Ok(text.strip_prefix(prefix).unwrap_or(text).into())
}

fn without_suffix(text: &str, suffix: &str) -> Result<Value, String> {
    Ok(text.strip_suffix(suffix).unwrap_or(text).into())
}

fn title(text: &str) -> String {
    let mut out = String::new();
    let mut starts = true;
    for c in text.chars() {
        if starts {
            out.extend(c.to_uppercase());
        } else {
            out.push(c);
        }
        starts = c.is_whitespace();
    }
    out
}

/// Where the character number `index` begins, or the end of the text.
fn offset(text: &str, index: usize) -> usize {
    let mut starts = text.char_indices().map(|(at, _)| at);
    starts.nth(index).unwrap_or(text.len())
}

/// The first characters of the text, or the last ones when `count` is negative.
fn truncated(text: &str, count: i64) -> &str {
    let length = count.unsigned_abs() as usize;
    if count >= 0 {
        &text[..offset(text, length)]
    } else {
        &text[offset(text, text.chars().count().saturating_sub(length))..]
    }
}

/// The characters from one index up to another. A negative start is the start of the text, and a
/// negative end its end.
fn part(text: &str, from: i64, to: i64) -> &str {
    if from < 0 {
        return &text[..offset(text, to.max(0) as usize)];
    }
    let rest = &text[offset(text, from as usize)..];
    match to {
        ..0 => rest,
        _ => &rest[..offset(rest, (to - from).max(0) as usize)],
    }
}

/// The text in a column, cut where it is too wide.
fn aligned(args: &[Value], right: bool) -> Result<Value, String> {
    let width = integer(args, 0)?.clamp(0, MAX_WIDTH) as usize;
    let text = text(args, 1)?;
    let length = text.chars().count();
    let pad = " ".repeat(width.saturating_sub(length));
    Ok(if right {
        pad + &text[offset(&text, length.saturating_sub(width))..]
    } else {
        text[..offset(&text, width)].to_owned() + &pad
    }
    .into())
}

fn indented(args: &[Value]) -> Result<String, String> {
    let pad = " ".repeat(integer(args, 0)?.clamp(0, 100) as usize);
    let mut out = String::new();
    for (i, line) in text(args, 1)?.split('\n').enumerate() {
        if i > 0 {
            append(&mut out, "\n")?;
        }
        append(&mut out, &pad)?;
        append(&mut out, line)?;
    }
    Ok(out)
}

fn replaced(text: &str, from: &str, to: &str, most: usize) -> Result<Value, String> {
    let mut out = String::new();
    let mut copied = 0;
    for (at, found) in text.match_indices(from).take(most) {
        append(&mut out, &text[copied..at])?;
        append(&mut out, to)?;
        copied = at + found.len();
    }
    append(&mut out, &text[copied..])?;
    Ok(out.into())
}

fn regex_replaced(args: &[Value], literal: bool) -> Result<Value, String> {
    let regex = re2::compile(&text(args, 0)?)?;
    let (text, to) = (text(args, 1)?, text(args, 2)?);
    // Every group can be the whole text.
    if !literal && to.matches('$').count().saturating_mul(text.len()) > MAX_BYTES * 2 {
        return Err(too_long());
    }
    let mut out = String::new();
    let mut copied = 0;
    for found in regex.captures_iter(&text) {
        let whole = found.get_match();
        append(&mut out, &text[copied..whole.start()])?;
        if literal {
            append(&mut out, &to)?;
        } else {
            let mut expanded = String::new();
            found.expand(&to, &mut expanded);
            append(&mut out, &expanded)?;
        }
        copied = whole.end();
    }
    append(&mut out, &text[copied..])?;
    Ok(out.into())
}

fn joined(args: &[Value], separator: &str) -> Result<Value, String> {
    let mut out = String::new();
    for (i, value) in args.iter().enumerate() {
        if i > 0 {
            append(&mut out, separator)?;
        }
        append(&mut out, &value.to_string())?;
    }
    Ok(out.into())
}

fn printf(format: &str, args: &[Value]) -> Result<String, String> {
    static VERB: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"%([-+ 0#]*)(\d*)(?:\.(\d*))?([%svqdfxXeg])").unwrap());
    let mut out = String::new();
    let mut copied = 0;
    let mut used = 0;
    for verb in VERB.captures_iter(format) {
        let whole = verb.get_match();
        append(&mut out, &format[copied..whole.start()])?;
        copied = whole.end();
        if &verb[4] == "%" {
            append(&mut out, "%")?;
            continue;
        }
        let size = |digits: &str| match digits.parse::<usize>() {
            Ok(size) if size > 1000 => Err("a width or precision is over 1000".to_owned()),
            Err(_) if !digits.is_empty() => Err("a width or precision is over 1000".to_owned()),
            size => Ok(size.unwrap_or(0)),
        };
        let width = size(&verb[2])?;
        let precision = verb.get(3).map(|p| size(p.as_str())).transpose()?;
        let value = get(args, used)?;
        used += 1;
        let written = match &verb[4] {
            "q" => format!("{:?}", value.to_string()),
            "x" => format!("{:x}", value.integer()),
            "X" => format!("{:X}", value.integer()),
            "d" => value.integer().to_string(),
            "f" => format!("{:.*}", precision.unwrap_or(6), value.float()),
            "e" => format!("{:.*e}", precision.unwrap_or(6), value.float()),
            _ => {
                let text = value.to_string();
                text[..precision.map_or(text.len(), |n| offset(&text, n))].to_owned()
            }
        };
        let pad = if verb[1].contains('0') { "0" } else { " " };
        let pad = pad.repeat(width.saturating_sub(written.chars().count()));
        let left = verb[1].contains('-');
        append(&mut out, if left { &written } else { &pad })?;
        append(&mut out, if left { &pad } else { &written })?;
    }
    append(&mut out, &format[copied..])?;
    Ok(out)
}

fn url_encoded(text: &str) -> String {
    let encoded: String = form_urlencoded::byte_serialize(text.as_bytes()).collect();
    encoded.replace('*', "%2A").replace("%7E", "~")
}

fn url_decoded(text: &str) -> Result<String, String> {
    let pair = format!("x={}", text.replace('&', "%26"));
    let decoded = form_urlencoded::parse(pair.as_bytes()).next();
    decoded
        .map(|(_, value)| value.into_owned())
        .ok_or_else(|| "the text cannot be decoded".into())
}

/// The decoded text, or what is wrong with it: a template goes on after a value it cannot decode.
fn base64_decoded(text: &str) -> String {
    match STANDARD.decode(text) {
        Ok(bytes) => String::from_utf8_lossy(&bytes).into_owned(),
        Err(e) => {
            let at = match e {
                DecodeError::InvalidByte(at, _) => at,
                _ => text.len() / 4 * 4,
            };
            format!("illegal base64 data at input byte {at}")
        }
    }
}
