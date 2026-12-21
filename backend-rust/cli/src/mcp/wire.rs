//! JSON-RPC framing and decoding as the Go SDK does it: encoding/json frames the stdio stream and
//! segmentio/encoding/json decodes each message. Kept in step with the HTTP transport's copy in src/mcp.rs.
use serde_json::{Value, json};

pub(super) fn quote(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        match c {
            '"' => out += "\\\"",
            '\\' => out += "\\\\",
            '\n' => out += "\\n",
            '\r' => out += "\\r",
            '\t' => out += "\\t",
            '\u{7}' => out += "\\a",
            '\u{8}' => out += "\\b",
            '\u{c}' => out += "\\f",
            '\u{b}' => out += "\\v",
            c if (c as u32) < 0x20 || c == '\u{7f}' => out += &format!("\\x{:02x}", c as u32),
            c if c.is_control() => out += &format!("\\u{:04x}", c as u32),
            c => out.push(c),
        }
    }
    out + "\""
}

pub(super) enum Message {
    Request {
        id: Option<Value>,
        method: String,
        params: Option<(Vec<u8>, Value)>,
    },
    Reply,
}

const WIRE: Ty = Ty::Struct(
    "jsonrpc2.wireDecode",
    &[
        ("jsonrpc", Ty::Str),
        ("id", Ty::Any),
        ("method", Ty::Any),
        ("params", Ty::Any),
        ("result", Ty::Any),
        (
            "error",
            Ty::Struct(
                "jsonrpc2.WireError",
                &[("code", Ty::I64), ("message", Ty::Str), ("data", Ty::Any)],
            ),
        ),
    ],
);

pub(super) fn decode(raw: &[u8]) -> std::result::Result<Message, String> {
    let p = Parser::new(raw);
    p.typed(0, &WIRE)
        .map_err(|e| format!("unmarshaling jsonrpc message: {e}"))?;
    let (mut tag, mut id, mut method, mut params) = (String::new(), None, None, None);
    for (key, start, end) in p.fields(0) {
        let value = &raw[start..end];
        match key.as_str() {
            "jsonrpc" if value[0] == b'"' => tag = p.text(start),
            "id" => id = Some(value),
            "method" => method = Some(value),
            "params" => params = Some(value),
            _ => {}
        }
    }
    if tag != "2.0" {
        return Err(format!(
            "invalid message version tag {}; expected \"2.0\"",
            quote(&tag)
        ));
    }
    let id = match id.filter(|v| *v != b"null") {
        None => None,
        Some(v) if v[0] == b'"' => Some(Value::String(Parser::new(v).text(0))),
        Some(v) if v[0] == b'-' || v[0].is_ascii_digit() => {
            let text = String::from_utf8_lossy(v);
            Some(json!(match text.parse::<i64>() {
                Ok(n) => n,
                Err(_) => match text.parse::<f64>() {
                    Ok(f) if f.is_finite() => {
                        if (i64::MIN as f64..-(i64::MIN as f64)).contains(&f) {
                            f as i64
                        } else {
                            i64::MIN
                        }
                    }
                    _ => return Err(format!("parse error: invalid numeric ID {}", quote(&text))),
                },
            }))
        }
        Some(v) => {
            return Err(format!(
                "parse error: invalid ID type {}",
                match v[0] {
                    b'{' => "map[string]interface {}",
                    b'[' => "[]interface {}",
                    _ => "bool",
                }
            ));
        }
    };
    let Some(method) = method else {
        return match id {
            None => Err("invalid request".into()),
            Some(_) => Ok(Message::Reply),
        };
    };
    let method = match method[0] {
        b'n' => String::new(),
        b'"' => Parser::new(method).text(0),
        _ => {
            return Err(format!(
                "unmarshaling jsonrpc message: {}",
                Parser::new(method).mismatch(0, "string")
            ));
        }
    };
    let params = params.map(|raw| (raw.to_vec(), Parser::new(raw).build(0)));
    Ok(Message::Request { id, method, params })
}

pub(super) fn read_batch(body: &[u8]) -> std::result::Result<(Vec<Message>, bool), String> {
    let (start, end) = unmarshal(body).map_err(|e| format!("unmarshaling jsonrpc message: {e}"))?;
    let raw = &body[start..end];
    match raw[0] {
        b'n' => Err("empty batch".into()),
        b'[' => {
            let p = Parser::new(raw);
            let items = p.items(0);
            if items.is_empty() {
                return Err("empty batch".into());
            }
            let messages = items
                .into_iter()
                .map(|(s, e)| decode(&raw[s..e]))
                .collect::<std::result::Result<_, _>>()?;
            Ok((messages, true))
        }
        _ => Ok((vec![decode(raw)?], false)),
    }
}

/// Go SDK method table: (notification, params may be missing).
pub(super) fn method_info(method: &str) -> Option<(bool, bool)> {
    Some(match method {
        "completion/complete"
        | "initialize"
        | "prompts/get"
        | "tools/call"
        | "resources/read"
        | "logging/setLevel"
        | "resources/subscribe"
        | "subscriptions/listen"
        | "resources/unsubscribe" => (false, false),
        "server/discover"
        | "ping"
        | "prompts/list"
        | "tools/list"
        | "resources/list"
        | "resources/templates/list"
        | "skills/list"
        | "skills/get" => (false, true),
        "notifications/cancelled"
        | "notifications/initialized"
        | "notifications/roots/list_changed" => (true, true),
        "notifications/progress" => (true, false),
        _ => return None,
    })
}

const META: (&str, Ty) = ("_meta", Ty::MapAny);
const CURSOR: (&str, Ty) = ("cursor", Ty::Str);
const URI: (&str, Ty) = ("uri", Ty::Str);

pub(super) fn params_type(method: &str) -> Option<Ty> {
    Some(match method {
        "completion/complete" => Ty::Struct(
            "mcp.CompleteParams",
            &[
                META,
                (
                    "argument",
                    Ty::Struct(
                        "mcp.CompleteParamsArgument",
                        &[("name", Ty::Str), ("value", Ty::Str)],
                    ),
                ),
                (
                    "context",
                    Ty::Struct("mcp.CompleteContext", &[("arguments", Ty::MapStr)]),
                ),
                (
                    "ref",
                    Ty::Struct(
                        "mcp.wireCompleteReference",
                        &[("type", Ty::Str), ("name", Ty::Str), ("uri", Ty::Str)],
                    ),
                ),
            ],
        ),
        "prompts/get" => Ty::Struct(
            "mcp.GetPromptParams",
            &[
                META,
                ("arguments", Ty::MapStr),
                ("name", Ty::Str),
                ("inputResponses", Ty::Any),
                ("requestState", Ty::Str),
            ],
        ),
        "tools/call" => Ty::Struct(
            "mcp.CallToolParamsRaw",
            &[
                META,
                ("name", Ty::Str),
                ("arguments", Ty::Any),
                ("inputResponses", Ty::Any),
            ],
        ),
        "resources/read" => Ty::Struct(
            "mcp.ReadResourceParams",
            &[
                META,
                URI,
                ("inputResponses", Ty::Any),
                ("requestState", Ty::Str),
            ],
        ),
        "logging/setLevel" => Ty::Struct("mcp.SetLoggingLevelParams", &[META, ("level", Ty::Str)]),
        "resources/subscribe" => Ty::Struct("mcp.SubscribeParams", &[META, URI]),
        "resources/unsubscribe" => Ty::Struct("mcp.UnsubscribeParams", &[META, URI]),
        "subscriptions/listen" => Ty::Struct(
            "mcp.SubscriptionsListenParams",
            &[
                META,
                (
                    "notifications",
                    Ty::Struct(
                        "mcp.NotificationSubscriptions",
                        &[
                            ("toolsListChanged", Ty::Bool),
                            ("promptsListChanged", Ty::Bool),
                            ("resourcesListChanged", Ty::Bool),
                            ("resourceSubscriptions", Ty::Any),
                        ],
                    ),
                ),
            ],
        ),
        "ping" => Ty::Struct("mcp.PingParams", &[META]),
        "prompts/list" => Ty::Struct("mcp.ListPromptsParams", &[META, CURSOR]),
        "tools/list" => Ty::Struct("mcp.ListToolsParams", &[META, CURSOR]),
        "resources/list" => Ty::Struct("mcp.ListResourcesParams", &[META, CURSOR]),
        "resources/templates/list" => {
            Ty::Struct("mcp.ListResourceTemplatesParams", &[META, CURSOR])
        }
        "skills/list" => Ty::Struct("mcpserver.listSkillsParams", &[META, CURSOR]),
        "skills/get" => Ty::Struct("mcpserver.getSkillParams", &[META, URI]),
        _ => return None,
    })
}

/// The Go SDK decodes JSON-RPC with segmentio/encoding/json; this follows its parser,
/// so a body is accepted, refused and described exactly as there.
#[derive(Clone, Copy)]
pub(super) enum Ty {
    Str,
    I64,
    Bool,
    Any,
    MapAny,
    MapStr,
    Struct(&'static str, &'static [(&'static str, Ty)]),
}

pub(super) struct TypeError {
    value: String,
    kind: String,
    parent: String,
    field: String,
}

impl std::fmt::Display for TypeError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        if self.parent.is_empty() && self.field.is_empty() {
            write!(
                f,
                "json: cannot unmarshal {} into Go value of type {}",
                self.value, self.kind
            )
        } else {
            write!(
                f,
                "json: cannot unmarshal {} into Go struct field {}.{} of type {}",
                self.value, self.parent, self.field, self.kind
            )
        }
    }
}

fn prefix(b: &[u8]) -> &[u8] {
    &b[..b.len().min(32)]
}

fn shown(b: &[u8]) -> String {
    let mut s = String::from_utf8_lossy(prefix(b)).into_owned();
    if b.len() >= 32 {
        s += "...";
    }
    s
}

pub(super) fn quoted(b: &[u8]) -> String {
    let mut v = prefix(b).to_vec();
    if b.len() >= 32 {
        v.extend_from_slice(b"...");
    }
    quote_bytes(&v)
}

pub(super) fn quote_bytes(b: &[u8]) -> String {
    let mut out = String::new();
    for chunk in b.utf8_chunks() {
        let q = quote(chunk.valid());
        out += &q[1..q.len() - 1];
        for byte in chunk.invalid() {
            out += &format!("\\x{byte:02x}");
        }
    }
    format!("\"{out}\"")
}

fn space(c: u8) -> bool {
    matches!(c, b' ' | b'\t' | b'\n' | b'\r')
}

fn unmarshal(data: &[u8]) -> std::result::Result<(usize, usize), String> {
    let mut depth = 0usize;
    let (mut string, mut escaped) = (false, false);
    for &b in data {
        if string {
            match b {
                _ if escaped => escaped = false,
                b'\\' => escaped = true,
                b'"' => string = false,
                _ => {}
            }
            continue;
        }
        match b {
            b'"' => string = true,
            b'{' | b'[' => {
                depth += 1;
                if depth > 1000 {
                    return Err("json: exceeded maximum nesting depth of 1000".into());
                }
            }
            b'}' | b']' => depth = depth.saturating_sub(1),
            _ => {}
        }
    }
    let p = Parser::new(data);
    let start = p.skip(0);
    if start == data.len() {
        return Err("EOF".into());
    }
    match p.value(start) {
        Ok(end) => Ok((start, end)),
        Err((_, rest)) if rest == data.len() => Err("unexpected EOF".into()),
        Err((message, _)) => Err(message),
    }
}

pub(super) struct Parser<'a> {
    b: &'a [u8],
    plain: bool,
    printable: bool,
}

type Parsed = std::result::Result<usize, (String, usize)>;

impl<'a> Parser<'a> {
    pub(super) fn new(b: &'a [u8]) -> Self {
        let mut s = b;
        while let [c, rest @ ..] = s
            && space(*c)
        {
            s = rest;
        }
        while let [rest @ .., c] = s
            && space(*c)
        {
            s = rest;
        }
        Parser {
            b,
            plain: !s.contains(&b'\\'),
            printable: s.iter().all(|c| (0x20..0x7f).contains(c)),
        }
    }

    fn skip(&self, mut i: usize) -> usize {
        while i < self.b.len() && space(self.b[i]) {
            i += 1
        }
        i
    }

    fn fail(&self, at: usize, message: &str, rest: usize) -> Parsed {
        Err((format!("json: {message}: {}", shown(&self.b[at..])), rest))
    }

    fn value(&self, i: usize) -> Parsed {
        let b = self.b;
        let end = b.len();
        if i == end {
            return self.fail(i, "unexpected end of JSON input", i);
        }
        match b[i] {
            b'{' => self.composite(i, b'}'),
            b'[' => self.composite(i, b']'),
            b'"' => self.string(i),
            c @ (b'n' | b't' | b'f') => {
                let word: &[u8] = match c {
                    b'n' => b"null",
                    b't' => b"true",
                    _ => b"false",
                };
                if b[i..].starts_with(word) {
                    Ok(i + word.len())
                } else if end - i < word.len() {
                    self.fail(i, "unexpected end of JSON input", end)
                } else {
                    let word = String::from_utf8_lossy(word);
                    self.fail(i, &format!("expected '{word}' but found invalid token"), i)
                }
            }
            b'-' | b'0'..=b'9' => self.number(i),
            c => self.fail(
                i,
                &format!(
                    "invalid character '{}' looking for beginning of value",
                    c as char
                ),
                i,
            ),
        }
    }

    fn number(&self, start: usize) -> Parsed {
        let b = self.b;
        let end = b.len();
        let digit = |j: usize| j < end && b[j].is_ascii_digit();
        let mut i = start;
        if b[i] == b'-' {
            i += 1;
        }
        if i == end {
            return self.fail(start, "missing number value after sign", end);
        }
        if !b[i].is_ascii_digit() {
            return self.fail(
                start,
                &format!("expected digit but got '{}'", b[i] as char),
                i,
            );
        }
        if b[i] == b'0' {
            i += 1;
            if i == end || !matches!(b[i], b'.' | b'e' | b'E') {
                return Ok(i);
            }
        }
        while digit(i) {
            i += 1
        }
        if i < end && b[i] == b'.' {
            i += 1;
            if i == end {
                return self.fail(start, "expected decimal part after '.'", end);
            }
            if !b[i].is_ascii_digit() {
                return self.fail(
                    start,
                    &format!("expected digit but found '{}'", b[i] as char),
                    i,
                );
            }
            while digit(i) {
                i += 1
            }
        }
        if i < end && matches!(b[i], b'e' | b'E') {
            i += 1;
            if i < end && matches!(b[i], b'+' | b'-') {
                i += 1;
            }
            if i == end {
                return self.fail(start, "missing exponent in number", end);
            }
            if !b[i].is_ascii_digit() {
                return self.fail(
                    start,
                    &format!("expected digit but found '{}'", b[i] as char),
                    end,
                );
            }
            while digit(i) {
                i += 1
            }
        }
        Ok(i)
    }

    fn unicode(&self, k: usize) -> std::result::Result<(), (String, usize)> {
        let b = self.b;
        if b.len() - k < 4 {
            return Err((
                format!(
                    "json: unicode code point must have at least 4 characters: {}",
                    shown(&b[k..])
                ),
                b.len() - k,
            ));
        }
        let hex = &b[k..k + 4];
        if !hex[0].is_ascii_hexdigit() {
            let inner = format!(
                "json: expected hexadecimal digit but found '{}': {}",
                hex[0] as char,
                shown(hex)
            );
            return Err((
                format!(
                    "json: parsing unicode code point: {inner}: {}",
                    shown(&b[k..])
                ),
                4,
            ));
        }
        if !hex.iter().all(u8::is_ascii_hexdigit) {
            return Err((
                format!("json: invalid unicode code point: {}", shown(&b[k..])),
                4,
            ));
        }
        Ok(())
    }

    fn string(&self, i: usize) -> Parsed {
        let b = self.b;
        let end = b.len();
        if end - i < 2 {
            return self.fail(i, "unexpected end of JSON input", end);
        }
        if b[i] != b'"' {
            return self.fail(i, "expected '\"' at the beginning of a string value", i);
        }
        let Some(n) = b[i + 1..].iter().position(|&c| c == b'"') else {
            return self.fail(i, "missing '\"' at the end of a string value", end);
        };
        let inner = &b[i + 1..i + 1 + n];
        if (self.plain || !inner.contains(&b'\\'))
            && (self.printable || inner.iter().all(|c| (0x20..0x7f).contains(c)))
        {
            return Ok(i + n + 2);
        }
        let mut j = i + 1;
        while j < end {
            match b[j] {
                b'\\' => {
                    j += 1;
                    if j < end {
                        match b[j] {
                            b'"' | b'\\' | b'/' | b'n' | b'r' | b't' | b'f' | b'b' => {}
                            b'u' => {
                                if let Err((message, n)) = self.unicode(j + 1) {
                                    return Err((message, j + 1 + n));
                                }
                                j += 4;
                            }
                            c => {
                                return self.fail(
                                    i,
                                    &format!(
                                        "invalid character '{}' in string escape code",
                                        c as char
                                    ),
                                    i,
                                );
                            }
                        }
                    }
                }
                b'"' => return Ok(j + 1),
                c if c < 0x20 => {
                    return self.fail(
                        i,
                        &format!("invalid character '{}' in string escape code", c as char),
                        i,
                    );
                }
                _ => {}
            }
            j += 1;
        }
        self.fail(i, "missing '\"' at the end of a string value", end)
    }

    fn composite(&self, i: usize, close: u8) -> Parsed {
        let b = self.b;
        let end = b.len();
        let object = close == b'}';
        if end - i < 2 {
            return self.fail(i, "unexpected end of JSON input", end);
        }
        let mut j = i + 1;
        let mut count = 0;
        loop {
            j = self.skip(j);
            if j == end {
                let message = if object {
                    "cannot decode object from empty input"
                } else {
                    "missing closing ']' after array value"
                };
                return self.fail(j, message, j);
            }
            if b[j] == close {
                return Ok(j + 1);
            }
            if count != 0 {
                if b[j] != b',' {
                    let what = if object {
                        "object field value"
                    } else {
                        "array element"
                    };
                    return self.fail(
                        j,
                        &format!("expected ',' after {what} but found '{}'", b[j] as char),
                        j,
                    );
                }
                j = self.skip(j + 1);
                if j == end {
                    return self.fail(j, "unexpected end of JSON input", j);
                }
                if b[j] == close {
                    return self.fail(j, "unexpected trailing comma after object field", j);
                }
            }
            if object {
                j = self.skip(self.string(j)?);
                if j == end {
                    return self.fail(j, "unexpected EOF after object field key", j);
                }
                if b[j] != b':' {
                    return self.fail(
                        j,
                        &format!(
                            "expected ':' after object field key but found '{}'",
                            b[j] as char
                        ),
                        j,
                    );
                }
                j = self.skip(j + 1);
            }
            j = self.value(j)?;
            count += 1;
        }
    }

    pub(super) fn text(&self, i: usize) -> String {
        let end = self.string(i).unwrap_or(i + 1);
        let s = &self.b[i + 1..end.saturating_sub(1).max(i + 1)];
        let mut out: Vec<u8> = Vec::with_capacity(s.len());
        let mut k = 0;
        let hex = |k: usize| {
            s.get(k..k + 4)
                .filter(|h| h.iter().all(u8::is_ascii_hexdigit))
                .and_then(|h| std::str::from_utf8(h).ok())
                .and_then(|h| u32::from_str_radix(h, 16).ok())
        };
        while k < s.len() {
            if s[k] != b'\\' || k + 1 >= s.len() {
                out.push(s[k]);
                k += 1;
                continue;
            }
            k += 1;
            let c = match s[k] {
                b'n' => b'\n',
                b'r' => b'\r',
                b't' => b'\t',
                b'b' => 8,
                b'f' => 12,
                b'u' => {
                    let mut r = hex(k + 1).unwrap_or(0xfffd);
                    k += 5;
                    if (0xd800..0xe000).contains(&r) {
                        r = match s.get(k..k + 2) == Some(b"\\u") {
                            false => 0xfffd,
                            true => match hex(k + 2) {
                                Some(low @ 0xdc00..0xe000) if r < 0xdc00 => {
                                    k += 6;
                                    0x10000 + ((r - 0xd800) << 10) + (low - 0xdc00)
                                }
                                _ => 0xfffd,
                            },
                        };
                    }
                    let c = char::from_u32(r).unwrap_or('\u{fffd}');
                    out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes());
                    continue;
                }
                c => c,
            };
            out.push(c);
            k += 1;
        }
        String::from_utf8_lossy(&out).into_owned()
    }

    pub(super) fn fields(&self, i: usize) -> Vec<(String, usize, usize)> {
        let mut out = vec![];
        if self.b.get(i) != Some(&b'{') {
            return out;
        }
        let mut j = self.skip(i + 1);
        while j < self.b.len() && self.b[j] == b'"' {
            let key = self.text(j);
            let Ok(after) = self.string(j) else { break };
            let start = self.skip(self.skip(after) + 1);
            let Ok(end) = self.value(start) else { break };
            out.push((key, start, end));
            j = self.skip(end);
            if self.b.get(j) == Some(&b',') {
                j = self.skip(j + 1);
            }
        }
        out
    }

    fn items(&self, i: usize) -> Vec<(usize, usize)> {
        let mut out = vec![];
        let mut j = self.skip(i + 1);
        while j < self.b.len() && self.b[j] != b']' {
            let Ok(end) = self.value(j) else { break };
            out.push((j, end));
            j = self.skip(end);
            if self.b.get(j) == Some(&b',') {
                j = self.skip(j + 1);
            }
        }
        out
    }

    pub(super) fn build(&self, i: usize) -> Value {
        match self.b.get(i) {
            Some(b'{') => Value::Object(
                self.fields(i)
                    .into_iter()
                    .map(|(k, s, _)| (k, self.build(s)))
                    .collect(),
            ),
            Some(b'[') => Value::Array(
                self.items(i)
                    .into_iter()
                    .map(|(s, _)| self.build(s))
                    .collect(),
            ),
            Some(b'"') => Value::String(self.text(i)),
            Some(b't') => Value::Bool(true),
            Some(b'f') => Value::Bool(false),
            Some(b'-' | b'0'..=b'9') => self
                .number(i)
                .ok()
                .and_then(|end| serde_json::from_slice(&self.b[i..end]).ok())
                .unwrap_or(Value::Null),
            _ => Value::Null,
        }
    }

    fn mismatch(&self, i: usize, kind: &str) -> TypeError {
        TypeError {
            value: quoted(&self.b[i..]),
            kind: kind.into(),
            parent: String::new(),
            field: String::new(),
        }
    }

    pub(super) fn typed(&self, i: usize, ty: &Ty) -> std::result::Result<(), TypeError> {
        let b = &self.b[i..];
        if b.starts_with(b"null") {
            return Ok(());
        }
        match *ty {
            Ty::Any => Ok(()),
            Ty::Str if b[0] == b'"' => Ok(()),
            Ty::Str => Err(self.mismatch(i, "string")),
            Ty::Bool if b.starts_with(b"true") || b.starts_with(b"false") => Ok(()),
            Ty::Bool => Err(self.mismatch(i, "bool")),
            Ty::I64 => self.int(i),
            Ty::MapAny | Ty::MapStr | Ty::Struct(..) if b.len() < 2 || b[0] != b'{' => Err(self
                .mismatch(
                    i,
                    match *ty {
                        Ty::MapAny => "map[string]interface {}",
                        Ty::MapStr => "map[string]string",
                        Ty::Struct(name, _) => name,
                        _ => "",
                    },
                )),
            Ty::MapAny => Ok(()),
            Ty::MapStr | Ty::Struct(..) => {
                for (key, start, _) in self.fields(i) {
                    let (parent, field) = match *ty {
                        Ty::Struct(name, fields) => match fields.iter().find(|f| f.0 == key) {
                            Some(f) => (name, f.1),
                            None => continue,
                        },
                        _ => ("map[string]string", Ty::Str),
                    };
                    if let Err(mut e) = self.typed(start, &field) {
                        e.parent = format!("{parent}{}", e.parent);
                        e.field = if e.field.is_empty() {
                            key
                        } else {
                            format!("{key}.{}", e.field)
                        };
                        return Err(e);
                    }
                }
                Ok(())
            }
        }
    }

    fn int(&self, i: usize) -> std::result::Result<(), TypeError> {
        let b = &self.b[i..];
        let overflow = || TypeError {
            value: format!("number {} overflows", shown(b)),
            kind: "int64".into(),
            parent: String::new(),
            field: String::new(),
        };
        let mut value: i64 = 0;
        let mut count = 0;
        if b[0] == b'-' {
            let lim = i64::MIN / 10;
            for &c in &b[1..] {
                if !c.is_ascii_digit() {
                    if count == 0 {
                        return Err(self.mismatch(i, "int64"));
                    }
                    break;
                }
                if value < lim {
                    return Err(overflow());
                }
                value = value.wrapping_mul(10);
                let x = (c - b'0') as i64;
                if value < i64::MIN.wrapping_add(x) {
                    return Err(overflow());
                }
                value -= x;
                count += 1;
            }
            count += 1;
        } else {
            while count < b.len() && b[count].is_ascii_digit() {
                let next = value
                    .wrapping_mul(10)
                    .wrapping_add((b[count] - b'0') as i64);
                if next < value {
                    return Err(overflow());
                }
                value = next;
                count += 1;
            }
            if count == 0 {
                return Err(self.mismatch(i, "int64"));
            }
        }
        if count < b.len() && matches!(b[count], b'.' | b'e' | b'E') {
            let end = self.number(i).unwrap_or(i + count + 1);
            return Err(TypeError {
                value: quoted(&self.b[i..end]),
                kind: "int64".into(),
                parent: String::new(),
                field: String::new(),
            });
        }
        Ok(())
    }
}
