//! A multipart/form-data body read the way net/http's ParseMultipartForm reads it, with
//! mime/multipart's limits: 1000 parts, 10000 header lines, and 10 MiB plus the in-memory
//! budget for values and header bytes.
use super::spool::{Body, Spool};
use std::{io, ops::Range};

pub enum Fail {
    /// multipart.ErrMessageTooLarge.
    TooLarge,
    /// The body ended before the form did.
    Short,
    Invalid,
    Spool(io::Error),
}
/// A file of the form: where the body holds it, or what its transfer encoding decoded to.
pub enum Data {
    At(Range<usize>),
    Decoded(Body),
}
impl Data {
    pub fn of<'a>(&'a self, body: &'a [u8]) -> &'a [u8] {
        match self {
            Self::At(range) => &body[range.clone()],
            Self::Decoded(data) => data,
        }
    }
}
#[derive(Default)]
pub struct Form {
    pub values: Vec<(String, Vec<u8>)>,
    pub files: Vec<(String, String, Data)>,
}
impl Form {
    pub fn value(&self, name: &str) -> String {
        self.values
            .iter()
            .find(|(n, _)| n == name)
            .map(|(_, v)| String::from_utf8_lossy(v).into_owned())
            .unwrap_or_default()
    }
}

fn token(c: u8) -> bool {
    c > b' ' && c < 0x7f && !b"()<>@,;:\\\"/[]?=".contains(&c)
}
/// mime.ParseMediaType: the lowercased type and its parameters, or `None` where Go errs.
pub fn media_type(v: &str) -> Option<(String, Vec<(String, String)>)> {
    let (base, mut rest) = v.split_once(';').unwrap_or((v, ""));
    let base = base.trim().to_ascii_lowercase();
    let (major, minor) = base.split_once('/').unwrap_or((&base, ""));
    if major.is_empty()
        || !major.bytes().all(token)
        || base.contains('/') && (minor.is_empty() || !minor.bytes().all(token))
    {
        return None;
    }
    let mut params: Vec<(String, String)> = vec![];
    let mut extended: Vec<(String, String)> = vec![];
    loop {
        rest = rest.trim_start_matches([' ', '\t', ';']);
        if rest.is_empty() {
            break;
        }
        let key_end = rest.bytes().position(|c| !token(c)).unwrap_or(rest.len());
        let key = rest[..key_end].to_ascii_lowercase();
        rest = rest[key_end..].trim_start();
        if key.is_empty() || !rest.starts_with('=') {
            return None;
        }
        rest = rest[1..].trim_start();
        let value = if let Some(quoted) = rest.strip_prefix('"') {
            let mut out = String::new();
            let mut chars = quoted.char_indices().peekable();
            let mut end = None;
            while let Some((i, c)) = chars.next() {
                match c {
                    '"' => {
                        end = Some(i + 1);
                        break;
                    }
                    // Only a special character is escaped: Windows paths keep their backslashes.
                    '\\' => match chars.next_if(|(_, c)| "()<>@,;:\\\"/[]?=".contains(*c)) {
                        Some((_, special)) => out.push(special),
                        None => out.push('\\'),
                    },
                    '\r' | '\n' => return None,
                    c => out.push(c),
                }
            }
            rest = &quoted[end?..];
            out
        } else {
            let end = rest.bytes().position(|c| !token(c)).unwrap_or(rest.len());
            if end == 0 {
                return None;
            }
            let v = rest[..end].to_owned();
            rest = &rest[end..];
            v
        };
        rest = rest.trim_start();
        if !rest.is_empty() && !rest.starts_with(';') {
            return None;
        }
        let list = if key.ends_with('*') {
            &mut extended
        } else {
            &mut params
        };
        if list.iter().any(|(k, _)| *k == key) {
            return None;
        }
        list.push((key, value));
    }
    for (key, value) in extended {
        let name = key.trim_end_matches('*');
        // decode2231Enc: a value it cannot decode leaves the plain parameter as it was.
        let mut parts = value.splitn(3, '\'');
        let (Some(charset), Some(_), Some(encoded)) = (parts.next(), parts.next(), parts.next())
        else {
            continue;
        };
        if !matches!(charset.to_ascii_lowercase().as_str(), "us-ascii" | "utf-8") {
            continue;
        }
        let Some(bytes) = unescape(encoded) else {
            continue;
        };
        let text = String::from_utf8_lossy(&bytes).into_owned();
        params.retain(|(k, _)| k != name);
        params.push((name.into(), text));
    }
    Some((base, params))
}
fn unescape(s: &str) -> Option<Vec<u8>> {
    let b = s.as_bytes();
    let mut out = vec![];
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            out.push(hex(b.get(i + 1..i + 3)?)?);
            i += 3
        } else {
            out.push(b[i]);
            i += 1
        }
    }
    Some(out)
}
/// filepath.Base.
fn base(p: &str) -> String {
    let trimmed = p.trim_end_matches('/');
    if trimmed.is_empty() {
        return if p.is_empty() { ".".into() } else { "/".into() };
    }
    trimmed.rsplit('/').next().unwrap_or(trimmed).into()
}
/// Two hex digits, as Go's ishex/fromHex take them: no sign.
fn hex(h: &[u8]) -> Option<u8> {
    match h {
        [a, b] if a.is_ascii_hexdigit() && b.is_ascii_hexdigit() => {
            u8::from_str_radix(std::str::from_utf8(h).ok()?, 16).ok()
        }
        _ => None,
    }
}
/// mime/quotedprintable's Reader over a whole part.
fn quoted_printable(data: &[u8]) -> Result<Body, Fail> {
    let discard = |b: &u8| matches!(b, b'\n' | b'\r' | b' ' | b'\t');
    let mut out = Spool::default();
    let mut lines = Reader { b: data, i: 0 };
    loop {
        let (whole, ended) = lines.line(true)?;
        let eof = !ended;
        let kept = whole.len() - whole.iter().rev().take_while(|b| discard(b)).count();
        let mut line = whole[..kept].to_vec();
        let mut broken = false;
        if line.last() == Some(&b'=') {
            let after = &whole[kept..];
            let after = &after[after
                .iter()
                .take_while(|b| matches!(b, b' ' | b'\t'))
                .count()..];
            line.pop();
            broken = !after.starts_with(b"\n")
                && !after.starts_with(b"\r\n")
                && !(after.is_empty() && !line.is_empty() && eof);
        } else if whole.ends_with(b"\r\n") {
            line.extend_from_slice(b"\r\n")
        } else if whole.ends_with(b"\n") {
            line.push(b'\n')
        }
        let mut j = 0;
        while j < line.len() {
            let mut b = line[j];
            match b {
                b'=' => match line.get(j + 1..j + 3).and_then(hex) {
                    Some(v) => {
                        b = v;
                        j += 2
                    }
                    None if line.len() - j >= 2 && !matches!(line[j + 1], b'\r' | b'\n') => {}
                    None => return Err(Fail::Invalid),
                },
                b'\t' | b'\r' | b'\n' | 0x80.. => {}
                b if !(b' '..=b'~').contains(&b) => return Err(Fail::Invalid),
                _ => {}
            }
            out.extend(&[b]);
            j += 1;
        }
        if broken {
            return Err(Fail::Invalid);
        }
        if out.full() {
            out.flush().map_err(Fail::Spool)?
        }
        if eof {
            return out.finish().map_err(Fail::Spool);
        }
    }
}

struct Reader<'a> {
    b: &'a [u8],
    i: usize,
}
impl<'a> Reader<'a> {
    /// bufio.Reader.ReadSlice('\n') over a 4096-byte buffer: the line, and whether it ended.
    fn line(&mut self, limited: bool) -> Result<(&'a [u8], bool), Fail> {
        let rest = &self.b[self.i..];
        match rest.iter().position(|c| *c == b'\n') {
            Some(n) if n >= 4096 && limited => Err(Fail::Invalid),
            None if rest.len() >= 4096 && limited => Err(Fail::Invalid),
            Some(n) => {
                self.i += n + 1;
                Ok((&rest[..=n], true))
            }
            None => {
                self.i = self.b.len();
                Ok((rest, false))
            }
        }
    }
}

fn skip(s: &[u8]) -> &[u8] {
    let n = s.iter().take_while(|c| matches!(c, b' ' | b'\t')).count();
    &s[n..]
}
pub fn parse(content_type: &str, body: &[u8]) -> Result<Form, Fail> {
    let (kind, params) = media_type(content_type).ok_or(Fail::Invalid)?;
    if kind != "multipart/form-data" {
        return Err(Fail::Invalid);
    }
    let boundary = params
        .iter()
        .find(|(k, _)| k == "boundary")
        .map(|(_, v)| v.clone())
        .ok_or(Fail::Invalid)?;
    if boundary.is_empty() {
        return Err(Fail::Invalid);
    }
    let dash = format!("--{boundary}").into_bytes();
    let mut nl: &[u8] = b"\r\n";
    let mut r = Reader { b: body, i: 0 };
    let mut form = Form::default();
    let mut parts_read = 0;
    let mut max_parts = 1000;
    let mut max_headers: i64 = 10000;
    let mut memory: i64 = (8 << 20) + (10 << 20);
    let mut file_memory: i64 = 8 << 20;
    loop {
        let mut expect_new = false;
        loop {
            let (line, ended) = r.line(true)?;
            let fin = line
                .strip_prefix(dash.as_slice())
                .and_then(|rest| rest.strip_prefix(b"--"))
                .is_some_and(|rest| {
                    let rest = skip(rest);
                    rest.is_empty() || rest == nl
                });
            if !ended {
                return if fin { Ok(form) } else { Err(Fail::Short) };
            }
            if let Some(rest) = line.strip_prefix(dash.as_slice()) {
                let after = skip(rest);
                if parts_read == 0 && after == b"\n" {
                    nl = b"\n";
                }
                if after == nl {
                    break;
                }
            }
            if fin {
                return Ok(form);
            }
            if expect_new {
                return Err(Fail::Invalid);
            }
            if parts_read == 0 {
                continue;
            }
            if line == nl {
                expect_new = true;
                continue;
            }
            return Err(Fail::Invalid);
        }
        parts_read += 1;
        let mut headers: Vec<(String, String)> = vec![];
        let mut limit = memory;
        loop {
            let (line, ended) = r.line(false)?;
            if !ended {
                return Err(Fail::Short);
            }
            let line = line.strip_suffix(b"\n").unwrap_or(line);
            let line = line.strip_suffix(b"\r").unwrap_or(line);
            if line.is_empty() {
                break;
            }
            max_headers -= 1;
            if max_headers < 0 {
                return Err(Fail::TooLarge);
            }
            if matches!(line[0], b' ' | b'\t') {
                return Err(Fail::Invalid);
            }
            let colon = line.iter().position(|c| *c == b':').ok_or(Fail::Invalid)?;
            let key = &line[..colon];
            if key.is_empty() || !key.iter().all(|c| token(*c)) {
                return Err(Fail::Invalid);
            }
            let value = String::from_utf8_lossy(&line[colon + 1..])
                .trim_matches([' ', '\t'])
                .to_owned();
            if value.bytes().any(|c| c < b' ' && c != b'\t' || c == 0x7f) {
                return Err(Fail::Invalid);
            }
            let key = String::from_utf8_lossy(key).to_ascii_lowercase();
            if !headers.iter().any(|(k, _)| *k == key) {
                limit -= key.len() as i64 + 100;
            }
            limit -= value.len() as i64;
            if limit < 0 {
                return Err(Fail::TooLarge);
            }
            headers.push((key, value));
        }
        if max_parts == 0 {
            return Err(Fail::TooLarge);
        }
        max_parts -= 1;
        let header = |name: &str| {
            headers
                .iter()
                .find(|(k, _)| k == name)
                .map(|(_, v)| v.as_str())
                .unwrap_or_default()
        };
        let (mut name, mut filename) = (String::new(), String::new());
        if let Some((kind, params)) = media_type(header("content-disposition")) {
            let param = |k: &str| {
                params
                    .iter()
                    .find(|(n, _)| n == k)
                    .map(|(_, v)| v.clone())
                    .unwrap_or_default()
            };
            if kind == "form-data" {
                name = param("name")
            }
            let f = param("filename");
            if !f.is_empty() {
                filename = base(&f)
            }
        }
        let rest = &body[r.i..];
        let mut marker = nl.to_vec();
        marker.extend_from_slice(&dash);
        let mut end = None;
        let mut from = 0;
        while let Some(at) = memchr::memmem::find(&rest[from..], &marker) {
            let at = from + at;
            let after = &rest[at + marker.len()..];
            let fits = match after {
                [] => true,
                [b' ' | b'\t' | b'\r' | b'\n', ..] => true,
                [b'-'] => false,
                [b'-', b'-', ..] => true,
                _ => false,
            };
            if fits {
                end = Some(at);
                break;
            }
            from = at + 1;
        }
        let Some(at) = end else {
            let budget = memory - name.len() as i64 - 200;
            return Err(
                if !name.is_empty()
                    && filename.is_empty()
                    && (budget < 0 || rest.len() as i64 > budget)
                {
                    Fail::TooLarge
                } else {
                    Fail::Short
                },
            );
        };
        let data = if header("content-transfer-encoding").eq_ignore_ascii_case("quoted-printable") {
            Data::Decoded(quoted_printable(&rest[..at])?)
        } else {
            Data::At(r.i..r.i + at)
        };
        r.i += at + nl.len();
        let len = data.of(body).len() as i64;
        if name.is_empty() {
            continue;
        }
        memory -= name.len() as i64 + 200;
        if memory < 0 {
            return Err(Fail::TooLarge);
        }
        if filename.is_empty() {
            memory -= len;
            if memory < 0 {
                return Err(Fail::TooLarge);
            }
            form.values.push((name, data.of(body).to_vec()));
            continue;
        }
        let size: i64 = 400
            + headers
                .iter()
                .map(|(k, v)| k.len() as i64 + 200 + v.len() as i64)
                .sum::<i64>();
        memory -= size + 300;
        if memory < 0 {
            return Err(Fail::TooLarge);
        }
        max_headers -= headers.len() as i64;
        if len <= file_memory {
            file_memory -= len;
            memory -= len;
        }
        form.files.push((name, filename, data));
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_backslash_escapes_only_special_characters() {
        let name = |v: &str| {
            let (_, params) = super::media_type(&format!("form-data; filename=\"{v}\""))?;
            Some(params[0].1.clone())
        };
        for (sent, read) in [
            (r"..\..\evil.js", r"..\..\evil.js"),
            (r"dist\app.js", r"dist\app.js"),
            (r"a\\b", r"a\b"),
            (r#"a\"b"#, r#"a"b"#),
            (r"a\/b", "a/b"),
            (r"a\ b", r"a\ b"),
        ] {
            assert_eq!(name(sent).as_deref(), Some(read), "{sent}");
        }
        assert_eq!(name(r"a\"), None);
    }
}
