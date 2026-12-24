//! A `multipart/form-data` body (RFC 7578) that was read whole: where it holds each text field
//! and each file.

use std::{borrow::Cow, ops::Range};

use percent_encoding::percent_decode_str;

const MAX_PARTS: usize = 1000;
const MAX_HEADERS: usize = 64 << 10;
const MAX_TEXT: usize = 64 << 10;

#[derive(Debug, PartialEq)]
pub enum Fail {
    TooManyParts,
    Malformed,
}

#[derive(Debug, PartialEq)]
pub struct File {
    pub name: String,
    pub data: Range<usize>,
}

#[derive(Default)]
pub struct Form {
    texts: Vec<(String, String)>,
    files: Vec<(String, File)>,
}

impl Form {
    pub fn parse(content_type: &str, body: &[u8]) -> Result<Form, Fail> {
        let header = Header::parse(content_type).ok_or(Fail::Malformed)?;
        let boundary = header
            .parameter("boundary")
            .filter(|boundary| !boundary.is_empty())
            .filter(|_| header.value.eq_ignore_ascii_case("multipart/form-data"))
            .ok_or(Fail::Malformed)?;
        let mut parts = Parts::new(body, &boundary)?;
        let mut form = Form::default();
        for count in 0.. {
            let Some((headers, data)) = parts.next()? else {
                break;
            };
            if count == MAX_PARTS {
                return Err(Fail::TooManyParts);
            }
            form.add(body, &headers, data)?;
        }
        Ok(form)
    }

    fn add(&mut self, body: &[u8], headers: &str, data: Range<usize>) -> Result<(), Fail> {
        let disposition = headers
            .split("\r\n")
            .filter_map(|line| line.split_once(':'))
            .find(|(name, _)| name.eq_ignore_ascii_case("content-disposition"))
            .and_then(|(_, value)| Header::parse(value))
            .filter(|disposition| disposition.value.eq_ignore_ascii_case("form-data"));
        let field = disposition.as_ref().and_then(|d| d.parameter("name"));
        let (Some(disposition), Some(field)) = (disposition, field) else {
            return Ok(());
        };
        match disposition.file_name() {
            Some(name) if !name.is_empty() => {
                let name = super::base(&name).to_owned();
                self.files.push((field, File { name, data }));
            }
            _ if data.len() > MAX_TEXT => return Err(Fail::Malformed),
            _ => {
                let text = String::from_utf8_lossy(&body[data]).into_owned();
                self.texts.push((field, text));
            }
        }
        Ok(())
    }

    /// The text of a field, empty when the form does not have it.
    pub fn text(&self, field: &str) -> &str {
        let found = self.texts.iter().find(|(name, _)| name == field);
        found.map_or("", |(_, text)| text)
    }

    pub fn into_files(self, field: &str) -> Vec<File> {
        let named = self.files.into_iter().filter(|(name, _)| name == field);
        named.map(|(_, file)| file).collect()
    }
}

/// The headers of a part, and where its data is.
type Part<'a> = (Cow<'a, str>, Range<usize>);

/// The parts of a body in order.
struct Parts<'a> {
    body: &'a [u8],
    /// The line break before a boundary belongs to the boundary.
    delimiter: Vec<u8>,
    /// Just behind the last boundary read.
    at: usize,
}

impl<'a> Parts<'a> {
    fn new(body: &'a [u8], boundary: &str) -> Result<Self, Fail> {
        let mut parts = Parts {
            body,
            delimiter: format!("\r\n--{boundary}").into_bytes(),
            at: 0,
        };
        let first = parts.delimiter[2..].to_owned();
        if body.starts_with(&first) {
            parts.at = first.len();
        } else {
            parts.data()?;
        }
        Ok(parts)
    }

    fn next(&mut self) -> Result<Option<Part<'a>>, Fail> {
        if self.body[self.at..].starts_with(b"--") {
            return Ok(None);
        }
        let padding = self.line_end()?;
        if !self.body[self.at..padding].trim_ascii().is_empty() {
            return Err(Fail::Malformed);
        }
        let start = padding + 2;
        self.at = start;
        loop {
            let end = self.line_end()?;
            if end == self.at {
                break;
            }
            self.at = end + 2;
            if self.at - start > MAX_HEADERS {
                return Err(Fail::Malformed);
            }
        }
        let headers = String::from_utf8_lossy(&self.body[start..self.at]);
        self.at += 2;
        Ok(Some((headers, self.data()?)))
    }

    /// Where the line at `at` ends.
    fn line_end(&self) -> Result<usize, Fail> {
        let end = memchr::memmem::find(&self.body[self.at..], b"\r\n").ok_or(Fail::Malformed)?;
        Ok(self.at + end)
    }

    /// Everything up to the next boundary, which is read with it.
    fn data(&mut self) -> Result<Range<usize>, Fail> {
        // An empty part has one line break between its headers and the boundary behind it.
        let start = self.at;
        let from = start.saturating_sub(2);
        let end = memchr::memmem::find(&self.body[from..], &self.delimiter);
        let end = from + end.ok_or(Fail::Malformed)?;
        self.at = end + self.delimiter.len();
        Ok(start.min(end)..end)
    }
}

/// A header value with parameters: `form-data; name="files"; filename="app.js"`.
struct Header<'a> {
    value: &'a str,
    parameters: Vec<(&'a str, Cow<'a, str>)>,
}

impl<'a> Header<'a> {
    fn parse(header: &'a str) -> Option<Self> {
        let (value, mut rest) = header.split_once(';').unwrap_or((header, ""));
        let mut parameters = vec![];
        loop {
            rest = rest.trim_start_matches([' ', '\t', ';']);
            if rest.trim_ascii_end().is_empty() {
                break;
            }
            let (name, after) = rest.split_once('=')?;
            let after = after.trim_ascii_start();
            let (text, after) = match after.strip_prefix('"') {
                Some(quoted) => {
                    let end = closing_quote(quoted)?;
                    (unescape(&quoted[..end]), &quoted[end + 1..])
                }
                None => {
                    let (token, after) = after.split_once(';').unwrap_or((after, ""));
                    (token.trim_ascii().into(), after)
                }
            };
            parameters.push((name.trim_ascii(), text));
            rest = after;
        }
        Some(Header {
            value: value.trim_ascii(),
            parameters,
        })
    }

    fn parameter(&self, name: &str) -> Option<String> {
        let mut found = self.parameters.iter();
        let found = found.find(|(key, _)| key.eq_ignore_ascii_case(name));
        found.map(|(_, text)| text.to_string())
    }

    /// The `filename*` some clients send for a name outside ASCII, else the plain one.
    fn file_name(&self) -> Option<String> {
        let extended = self.parameter("filename*").and_then(|text| {
            let (charset, rest) = text.split_once('\'')?;
            let (_language, encoded) = rest.split_once('\'')?;
            let decoded = percent_decode_str(encoded).decode_utf8_lossy();
            charset
                .eq_ignore_ascii_case("utf-8")
                .then(|| decoded.into_owned())
        });
        extended.or_else(|| self.parameter("filename"))
    }
}

fn closing_quote(quoted: &str) -> Option<usize> {
    let mut escaped = false;
    quoted.bytes().position(|c| {
        let closes = c == b'"' && !escaped;
        escaped = c == b'\\' && !escaped;
        closes
    })
}

/// Only a quote or a backslash is escaped: Windows paths keep the other backslashes.
fn unescape(quoted: &str) -> Cow<'_, str> {
    if !quoted.contains('\\') {
        return quoted.into();
    }
    let mut text = String::with_capacity(quoted.len());
    let mut chars = quoted.chars().peekable();
    while let Some(c) = chars.next() {
        let escaped = (c == '\\')
            .then(|| chars.next_if(|next| matches!(next, '"' | '\\')))
            .flatten();
        text.push(escaped.unwrap_or(c));
    }
    text.into()
}

#[cfg(test)]
mod tests {
    use super::{Fail, File, Form, MAX_PARTS};

    fn part(disposition: &str, data: &str) -> String {
        format!("--b\r\nContent-Disposition: form-data; {disposition}\r\n\r\n{data}\r\n")
    }

    fn parse(body: &str) -> Result<Form, Fail> {
        Form::parse("multipart/form-data; boundary=b", body.as_bytes())
    }

    fn file_name(parameters: &str) -> Option<String> {
        let form = parse(&format!("{}--b--", part(parameters, "x"))).ok()?;
        let file = form.into_files("f").pop()?;
        Some(file.name)
    }

    #[test]
    fn reads_fields_and_files() {
        let body = format!(
            "preamble\r\n{}{}{}--b--\r\nepilogue",
            part("name=arch", "arm64"),
            part(r#"name="files"; filename="dir/app.js""#, "one\r\n--two"),
            part(r#"name="files"; filename="empty.js""#, ""),
        );
        let form = parse(&body).unwrap_or_else(|_| panic!("refused"));
        assert_eq!(form.text("arch"), "arm64");
        assert_eq!(form.text("missing"), "");
        let files = form.into_files("files");
        let read: Vec<_> = files
            .iter()
            .map(|File { name, data }| (name.as_str(), &body[data.clone()]))
            .collect();
        assert_eq!(read, [("app.js", "one\r\n--two"), ("empty.js", "")]);
    }

    #[test]
    fn a_part_may_lack_headers_and_data() {
        for body in ["--b\r\n\r\n\r\n--b--", "--b\r\n\r\n--b--", "--b--"] {
            assert!(parse(body).is_ok(), "{body:?}");
        }
    }

    #[test]
    fn refuses_what_is_cut_short_or_too_long() {
        let whole = format!("{}--b--", part(r#"name="f"; filename="a""#, "x"));
        for end in 0..whole.len() {
            assert_eq!(parse(&whole[..end]).err(), Some(Fail::Malformed), "{end}");
        }
        let parts = |count: usize| part("name=n", "x").repeat(count) + "--b--";
        assert!(parse(&parts(MAX_PARTS)).is_ok());
        assert_eq!(parse(&parts(MAX_PARTS + 1)).err(), Some(Fail::TooManyParts));
        let headers = "X-Long: value\r\n".repeat(10_000);
        let long = format!("--b\r\n{headers}\r\nx\r\n--b--");
        assert_eq!(parse(&long).err(), Some(Fail::Malformed));
    }

    #[test]
    fn a_backslash_escapes_only_quotes_and_itself() {
        for (sent, read) in [
            (r"..\..\evil.js", r"..\..\evil.js"),
            (r"dist\app.js", r"dist\app.js"),
            (r"a\\b", r"a\b"),
            (r#"a\"b"#, r#"a"b"#),
        ] {
            let parameters = format!(r#"name="f"; filename="{sent}""#);
            assert_eq!(file_name(&parameters).as_deref(), Some(read), "{sent}");
        }
    }

    #[test]
    fn a_name_outside_ascii_wins_over_its_plain_form() {
        for (extended, read) in [
            ("UTF-8''caf%C3%A9.js", "café.js"),
            ("latin1''x%41.js", "plain.js"),
            ("x.js", "plain.js"),
        ] {
            let parameters = format!(r#"name="f"; filename="plain.js"; filename*={extended}"#);
            assert_eq!(file_name(&parameters).as_deref(), Some(read), "{extended}");
        }
    }
}
