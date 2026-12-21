use super::*;

fn quote_char(rest: &[u8]) -> String {
    let len = rest
        .first()
        .map_or(1, |&c| match c {
            0xc0..0xe0 => 2,
            0xe0..0xf0 => 3,
            0xf0.. => 4,
            _ => 1,
        })
        .min(rest.len());
    match std::str::from_utf8(&rest[..len])
        .ok()
        .and_then(|s| s.chars().next())
    {
        Some('\'') => "'\\''".into(),
        Some('"') => "'\"'".into(),
        Some(c) => {
            let q = quote(&c.to_string());
            format!("'{}'", &q[1..q.len() - 1])
        }
        None => format!("'\\x{:02x}'", rest[0]),
    }
}
fn quote_sequence(b: &[u8]) -> String {
    match std::str::from_utf8(b) {
        Ok(s)
            if !s
                .chars()
                .any(|c| c == '`' || c != '\t' && (c < ' ' || c == '\x7f')) =>
        {
            format!("`{s}`")
        }
        _ => quote(&String::from_utf8_lossy(b)),
    }
}
struct Scan<'a> {
    b: &'a [u8],
    i: usize,
}
type Scanned = std::result::Result<(), Option<String>>;
impl Scan<'_> {
    fn bad(&self, context: &str) -> Scanned {
        let rest = &self.b[self.i.saturating_sub(1)..];
        Err(Some(format!(
            "invalid character {} {context}",
            quote_char(rest)
        )))
    }
    fn next(&mut self) -> std::result::Result<u8, Option<String>> {
        let c = *self.b.get(self.i).ok_or(None)?;
        self.i += 1;
        Ok(c)
    }
    fn token(&mut self) -> std::result::Result<u8, Option<String>> {
        loop {
            match self.next()? {
                b' ' | b'\t' | b'\n' | b'\r' => {}
                c => return Ok(c),
            }
        }
    }
    fn peek(&self) -> Option<u8> {
        self.b.get(self.i).copied()
    }
    fn digits(&mut self) {
        while self.peek().is_some_and(|c| c.is_ascii_digit()) {
            self.i += 1
        }
    }
    fn value(&mut self, c: u8) -> Scanned {
        match c {
            b'{' => {
                let mut c = self.token()?;
                if c == b'}' {
                    return Ok(());
                }
                loop {
                    if c != b'"' {
                        return self.bad("looking for beginning of object key string");
                    }
                    self.string()?;
                    if self.token()? != b':' {
                        return self.bad("after object key");
                    }
                    let first = self.token()?;
                    self.value(first)?;
                    match self.token()? {
                        b',' => c = self.token()?,
                        b'}' => return Ok(()),
                        _ => return self.bad("after object key:value pair"),
                    }
                }
            }
            b'[' => {
                let mut c = self.token()?;
                if c == b']' {
                    return Ok(());
                }
                loop {
                    self.value(c)?;
                    match self.token()? {
                        b',' => c = self.token()?,
                        b']' => return Ok(()),
                        _ => return self.bad("after array element"),
                    }
                }
            }
            b'"' => self.string(),
            b'-' | b'0'..=b'9' => self.number(c),
            b't' => self.literal("true"),
            b'f' => self.literal("false"),
            b'n' => self.literal("null"),
            _ => self.bad("looking for beginning of value"),
        }
    }
    fn string(&mut self) -> Scanned {
        loop {
            match self.next()? {
                b'"' => return Ok(()),
                b'\\' => {
                    let start = self.i - 1;
                    let escape = |s: &Self| {
                        let end = if s.b.get(start + 1) == Some(&b'u') {
                            start + 6
                        } else {
                            start + 2
                        };
                        Err(Some(format!(
                            "invalid escape sequence {} in string",
                            quote_sequence(&s.b[start..end.min(s.b.len())])
                        )))
                    };
                    match self.next()? {
                        b'"' | b'\\' | b'/' | b'b' | b'f' | b'n' | b'r' | b't' => {}
                        b'u' => {
                            for _ in 0..4 {
                                if !self.next()?.is_ascii_hexdigit() {
                                    return escape(self);
                                }
                            }
                        }
                        _ => return escape(self),
                    }
                }
                c if c < 0x20 => return self.bad("in string"),
                _ => {}
            }
        }
    }
    fn number(&mut self, c: u8) -> Scanned {
        let digit = |s: &mut Self| -> Scanned {
            if s.next()?.is_ascii_digit() {
                s.digits();
                Ok(())
            } else {
                s.bad("in numeric literal")
            }
        };
        if c == b'-' {
            if self.peek() == Some(b'0') {
                self.i += 1
            } else {
                digit(self)?
            }
        } else if c != b'0' {
            self.digits()
        }
        if self.peek() == Some(b'.') {
            self.i += 1;
            digit(self)?
        }
        if matches!(self.peek(), Some(b'e' | b'E')) {
            self.i += 1;
            if matches!(self.peek(), Some(b'+' | b'-')) {
                self.i += 1
            }
            digit(self)?
        }
        Ok(())
    }
    fn literal(&mut self, word: &str) -> Scanned {
        for expected in word.bytes().skip(1) {
            if self.next()? != expected {
                return self.bad(&format!(
                    "in literal {word} (expecting {})",
                    quote_char(&[expected])
                ));
            }
        }
        Ok(())
    }
}

/// What Go's `readJSONFile` reports for a request file: one JSON document, decoded or refused
/// with the decoder's own words.
pub fn document(data: &[u8]) -> std::result::Result<Value, String> {
    let mut scan = Scan { b: data, i: 0 };
    let first = scan.token().map_err(|_| "EOF".to_string())?;
    match scan.value(first) {
        Ok(()) => {}
        Err(None) => return Err("unexpected EOF".into()),
        Err(Some(message)) => return Err(message),
    }
    if !data[scan.i..].iter().all(u8::is_ascii_whitespace) {
        return Err("expected exactly one JSON document".into());
    }
    serde_json::from_slice(data).map_err(|e| e.to_string())
}

/// The length of the first JSON value in `data`, which starts at the value, as Go's stream
/// decoder frames it. `Err(None)` when more input is needed.
pub fn frame(data: &[u8]) -> std::result::Result<usize, Option<String>> {
    let mut scan = Scan { b: data, i: 0 };
    let first = scan.token()?;
    scan.value(first)?;
    Ok(scan.i)
}

/// The syntax error json.Unmarshal reports for `data`, if any.
pub fn unmarshal_syntax(data: &[u8]) -> Option<String> {
    let mut scan = Scan { b: data, i: 0 };
    let eof = || Some("unexpected end of JSON input".to_string());
    let Ok(first) = scan.token() else {
        return eof();
    };
    match scan.value(first) {
        Ok(()) => {}
        Err(None) => return eof(),
        Err(message) => return message,
    }
    match scan.token() {
        Err(_) => None,
        Ok(_) => scan.bad("after top-level value").err().flatten(),
    }
}
