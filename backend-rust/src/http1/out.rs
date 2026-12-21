//! The response side: gzhttp's GzipResponseWriter over net/http's response, bufio and
//! chunkWriter, so headers, framing and connection reuse come out as Go writes them.

use super::*;
use axum::response::Response;
use http_body::Body as _;
use std::io::Write as _;

const MIN_SIZE: usize = 1024;
const BUFFER: usize = 2048;

/// The paths compressResponses leaves to the router unwrapped.
pub fn plain(path: &[u8]) -> bool {
    [
        &b"/api/report"[..],
        b"/api/otel/",
        b"/api/profiles/ingest",
        b"/api/runners/",
        b"/mcp",
    ]
    .iter()
    .any(|p| path.starts_with(p))
}

#[derive(Clone, Copy, PartialEq)]
pub enum Encoding {
    None,
    Gzip,
    Zstd,
}

fn parse_coding(s: &str) -> (String, f64) {
    if !s.contains(';') {
        return (s.trim().to_ascii_lowercase(), 1.0);
    }
    let mut coding = String::new();
    let mut q = 1.0;
    for (n, part) in s.split(';').enumerate() {
        let part = part.trim();
        if n == 0 {
            coding = part.to_ascii_lowercase();
        } else if part.len() >= 2 && part[..2].eq_ignore_ascii_case("q=") {
            q = go_parse_float(&part[2..]).clamp(0.0, 1.0);
        }
    }
    (coding, q)
}

/// strconv.ParseFloat's value, 0 where it fails.
fn go_parse_float(s: &str) -> f64 {
    let t = s.trim_start_matches(['+', '-']);
    if t.eq_ignore_ascii_case("inf") || t.eq_ignore_ascii_case("infinity") {
        return if s.starts_with('-') {
            f64::NEG_INFINITY
        } else {
            f64::INFINITY
        };
    }
    if t.is_empty()
        || !t
            .bytes()
            .all(|c| c.is_ascii_digit() || matches!(c, b'.' | b'e' | b'E' | b'+' | b'-' | b'_'))
    {
        return 0.0;
    }
    s.replace('_', "").parse().unwrap_or(0.0)
}

fn q_value(header: &str, enc: &str) -> f64 {
    for part in header.trim().split(',') {
        let (coding, q) = parse_coding(part);
        if !part.is_empty() && coding == enc {
            return q;
        }
    }
    0.0
}

impl Encoding {
    /// gzhttp's selectEncoding with zstd preferred on equal weights.
    pub fn select(method: &str, accept: Option<&[u8]>) -> Self {
        let ae = String::from_utf8_lossy(accept.unwrap_or_default());
        if method == "HEAD" || ae.is_empty() {
            return Encoding::None;
        }
        let (g, z) = (q_value(&ae, "gzip"), q_value(&ae, "zstd"));
        match (g > 0.0, z > 0.0) {
            (false, false) => Encoding::None,
            (true, false) => Encoding::Gzip,
            (false, true) => Encoding::Zstd,
            _ if g > z => Encoding::Gzip,
            _ => Encoding::Zstd,
        }
    }
}

fn compressible(ct: &str) -> bool {
    let ct = ct.trim().to_ascii_lowercase();
    if ct.starts_with("text/event-stream") {
        return false;
    }
    if ct.is_empty() {
        return true;
    }
    ![
        "compress", "zip", "snappy", "lzma", "xz", "zstd", "brotli", "stuffit",
    ]
    .iter()
    .any(|s| ct.contains(s))
        && !["video/", "audio/", "image/jp"]
            .iter()
            .any(|p| ct.starts_with(p))
}

fn body_allowed(status: u16) -> bool {
    !(100..=199).contains(&status) && status != 204 && status != 304
}

pub fn status_text(code: u16) -> &'static str {
    match code {
        100 => "Continue",
        101 => "Switching Protocols",
        102 => "Processing",
        103 => "Early Hints",
        104 => "Upload Resumption Supported",
        200 => "OK",
        201 => "Created",
        202 => "Accepted",
        203 => "Non-Authoritative Information",
        204 => "No Content",
        205 => "Reset Content",
        206 => "Partial Content",
        207 => "Multi-Status",
        208 => "Already Reported",
        226 => "IM Used",
        300 => "Multiple Choices",
        301 => "Moved Permanently",
        302 => "Found",
        303 => "See Other",
        304 => "Not Modified",
        305 => "Use Proxy",
        307 => "Temporary Redirect",
        308 => "Permanent Redirect",
        400 => "Bad Request",
        401 => "Unauthorized",
        402 => "Payment Required",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        406 => "Not Acceptable",
        407 => "Proxy Authentication Required",
        408 => "Request Timeout",
        409 => "Conflict",
        410 => "Gone",
        411 => "Length Required",
        412 => "Precondition Failed",
        413 => "Request Entity Too Large",
        414 => "Request URI Too Long",
        415 => "Unsupported Media Type",
        416 => "Requested Range Not Satisfiable",
        417 => "Expectation Failed",
        418 => "I'm a teapot",
        421 => "Misdirected Request",
        422 => "Unprocessable Entity",
        423 => "Locked",
        424 => "Failed Dependency",
        425 => "Too Early",
        426 => "Upgrade Required",
        428 => "Precondition Required",
        429 => "Too Many Requests",
        431 => "Request Header Fields Too Large",
        451 => "Unavailable For Legal Reasons",
        500 => "Internal Server Error",
        501 => "Not Implemented",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        504 => "Gateway Timeout",
        505 => "HTTP Version Not Supported",
        506 => "Variant Also Negotiates",
        507 => "Insufficient Storage",
        508 => "Loop Detected",
        510 => "Not Extended",
        511 => "Network Authentication Required",
        _ => "",
    }
}

/// net/http's response with the headers a handler set, in Go's canonical key form.
struct Writer<'a> {
    ex: &'a mut Exchange,
    header: Vec<(String, Vec<Vec<u8>>)>,
    status: u16,
    wrote_header: bool,
    content_length: i64,
    written: i64,
    buf: Vec<u8>,
    cw_wrote: bool,
    chunking: bool,
    out: Vec<u8>,
    handler_done: bool,
    close_after_reply: bool,
    limit_hit: bool,
    werr: bool,
}

impl Writer<'_> {
    fn get(&self, key: &str) -> Option<&[u8]> {
        self.header
            .iter()
            .find(|(k, _)| k == key)
            .and_then(|(_, v)| v.first())
            .map(|v| &v[..])
    }
    fn get_str(&self, key: &str) -> String {
        String::from_utf8_lossy(self.get(key).unwrap_or_default()).into_owned()
    }
    fn has(&self, key: &str) -> bool {
        self.header.iter().any(|(k, _)| k == key)
    }
    fn del(&mut self, key: &str) {
        self.header.retain(|(k, _)| k != key)
    }
    fn set(&mut self, key: &str, value: &[u8]) {
        self.del(key);
        self.header.push((key.into(), vec![value.to_vec()]));
    }

    fn write_header(&mut self, code: u16) {
        if self.wrote_header {
            return;
        }
        if code >= 200 {
            let mut rd = self.ex.conn.rd.lock().unwrap();
            if let Continue::Wanted = rd.body.cont {
                rd.body.cont = Continue::Done;
                self.close_after_reply = true;
            }
        }
        self.wrote_header = true;
        self.status = code;
        if let Some(cl) = self.get("Content-Length").filter(|v| !v.is_empty()) {
            match std::str::from_utf8(cl)
                .ok()
                .and_then(|s| s.parse::<i64>().ok())
                .filter(|&v| v >= 0)
            {
                Some(v) => self.content_length = v,
                None => self.del("Content-Length"),
            }
        }
    }

    async fn write(&mut self, mut data: &[u8]) {
        if !self.wrote_header {
            self.write_header(200);
        }
        if data.is_empty() || !body_allowed(self.status) {
            return;
        }
        self.written += data.len() as i64;
        if self.content_length != -1 && self.written > self.content_length {
            return;
        }
        while data.len() > BUFFER - self.buf.len() {
            if self.buf.is_empty() {
                self.cw_write(data).await;
                return;
            }
            let n = BUFFER - self.buf.len();
            self.buf.extend_from_slice(&data[..n]);
            data = &data[n..];
            let full = std::mem::take(&mut self.buf);
            self.cw_write(&full).await;
        }
        self.buf.extend_from_slice(data);
    }

    async fn cw_write(&mut self, p: &[u8]) {
        if !self.cw_wrote {
            self.cw_header(p).await;
        }
        if self.ex.method == "HEAD" {
            return;
        }
        if self.chunking {
            self.out.extend(format!("{:x}\r\n", p.len()).bytes());
        }
        self.out.extend_from_slice(p);
        if self.chunking {
            self.out.extend_from_slice(b"\r\n");
        }
        if self.out.len() >= 4096 {
            self.send().await;
        }
    }

    async fn send(&mut self) {
        if !self.out.is_empty() && !self.werr && self.ex.conn.write(&self.out).await.is_err() {
            self.werr = true;
        }
        self.out.clear();
    }

    async fn flush(&mut self) {
        if !self.wrote_header {
            self.write_header(200);
        }
        if !self.buf.is_empty() {
            let buf = std::mem::take(&mut self.buf);
            self.cw_write(&buf).await;
        }
        if !self.cw_wrote {
            self.cw_header(&[]).await;
        }
        self.send().await;
    }

    async fn finish(&mut self) {
        self.handler_done = true;
        if !self.wrote_header {
            self.write_header(200);
        }
        if !self.buf.is_empty() {
            let buf = std::mem::take(&mut self.buf);
            self.cw_write(&buf).await;
        }
        if !self.cw_wrote {
            self.cw_header(&[]).await;
        }
        if self.chunking {
            self.out.extend_from_slice(b"0\r\n\r\n");
        }
        self.send().await;
        if let Continue::Wanted = self.ex.conn.rd.lock().unwrap().body.cont {
            self.close_after_reply = true;
        }
        discard(&self.ex.conn, self.ex.deadline).await;
    }

    fn reuse(&self) -> bool {
        let early = self.ex.conn.rd.lock().unwrap().body.early_close;
        !(self.close_after_reply
            || self.limit_hit
            || self.ex.method != "HEAD"
                && self.content_length != -1
                && body_allowed(self.status)
                && self.content_length != self.written
            || self.werr
            || early)
    }

    async fn cw_header(&mut self, p: &[u8]) {
        if self.cw_wrote {
            return;
        }
        self.cw_wrote = true;
        let is_head = self.ex.method == "HEAD";
        let is_connect = self.ex.method == "CONNECT";
        let proto11 = self.ex.major > 1 || self.ex.major == 1 && self.ex.minor >= 1;
        let keep_alives = self.ex.keep_alives;
        let te = self.get_str("Transfer-Encoding");
        let has_te = !te.is_empty();
        let (mut set_cl, mut set_ct, mut set_conn, mut set_te) = (None, None, None, None);
        if self.handler_done
            && !has_te
            && body_allowed(self.status)
            && !self.has("Content-Length")
            && (!is_head || !p.is_empty())
        {
            self.content_length = p.len() as i64;
            set_cl = Some(p.len());
        }
        if self.ex.wants10_keep_alive
            && keep_alives
            && !self.get_str("Content-Length").is_empty()
            && self.get_str("Connection") == "keep-alive"
        {
            self.close_after_reply = false;
        }
        let mut has_cl = self.content_length != -1;
        if self.ex.wants10_keep_alive && (is_head || has_cl || !body_allowed(self.status)) {
            if !self.has("Connection") {
                set_conn = Some("keep-alive");
            }
        } else if !proto11 || self.ex.wants_close {
            self.close_after_reply = true;
        }
        if self.get_str("Connection") == "close" || !keep_alives {
            self.close_after_reply = true;
        }
        if self.ex.expect_continue && self.ex.conn.rd.lock().unwrap().body.remains() {
            self.close_after_reply = true;
        }
        if is_connect || self.limit_hit {
            self.close_after_reply = true;
        }
        if self.ex.content_length != 0 && !self.close_after_reply {
            let (closed, saw_eof, unread) = {
                let rd = self.ex.conn.rd.lock().unwrap();
                let unread = match rd.body.framing {
                    Framing::Length(n) if !rd.body.saw_eof => n,
                    _ => 0,
                };
                (rd.body.closed, rd.body.saw_eof, unread)
            };
            if closed {
                if !saw_eof {
                    self.close_after_reply = true;
                }
            } else if unread >= POST_HANDLER_READ {
                self.limit_hit = true;
                self.del("Connection");
                set_conn = Some("close");
            } else if !discard(&self.ex.conn, self.ex.deadline).await {
                self.close_after_reply = true;
            }
        }
        if body_allowed(self.status) {
            if self.get_str("Content-Encoding").is_empty()
                && !self.has("Content-Type")
                && !has_te
                && !p.is_empty()
            {
                set_ct = Some(sniff::detect(p));
            }
        } else {
            for k in if self.status == 304 {
                &["Content-Type", "Content-Length", "Transfer-Encoding"][..]
            } else {
                &["Content-Length", "Transfer-Encoding"][..]
            } {
                self.del(k);
            }
        }
        let date = (!self.has("Date")).then(|| {
            chrono::Utc::now()
                .format("%a, %d %b %Y %H:%M:%S GMT")
                .to_string()
        });
        if has_cl && has_te && te != "identity" {
            self.del("Content-Length");
            has_cl = false;
        }
        let connected = is_connect && (200..300).contains(&self.status);
        if connected {
            self.del("Transfer-Encoding");
            self.del("Content-Length");
            set_cl = None;
        } else if is_head || !body_allowed(self.status) || self.status == 204 || has_cl {
            self.del("Transfer-Encoding");
        } else if proto11 {
            if has_te && te == "identity" {
                self.chunking = false;
                self.close_after_reply = true;
                self.del("Transfer-Encoding");
            } else {
                self.chunking = true;
                set_te = Some("chunked");
                if has_te && te == "chunked" {
                    self.del("Transfer-Encoding");
                }
            }
        } else {
            self.close_after_reply = true;
            self.del("Transfer-Encoding");
        }
        if self.chunking {
            self.del("Content-Length");
        }
        if self.limit_hit {
            self.close_after_reply = true;
        }
        let switching = self.status == 101 && self.has("Upgrade");
        if self.close_after_reply
            && (!keep_alives || !has_token(self.get("Connection").unwrap_or_default(), b"close"))
            && !switching
        {
            self.del("Connection");
            set_conn = Some(if proto11 && !connected { "close" } else { "" });
        }
        let text = status_text(self.status);
        let line = if text.is_empty() {
            format!("{:03} status code {}", self.status, self.status)
        } else {
            format!("{} {text}", self.status)
        };
        let head = &mut self.out;
        head.extend(format!("HTTP/1.{} {line}\r\n", if proto11 { 1 } else { 0 }).bytes());
        let mut keys: Vec<&(String, Vec<Vec<u8>>)> = self.header.iter().collect();
        keys.sort_by(|a, b| a.0.cmp(&b.0));
        for (k, values) in keys {
            for v in values {
                let v: Vec<u8> = v
                    .iter()
                    .map(|&c| if c == b'\n' || c == b'\r' { b' ' } else { c })
                    .collect();
                head.extend_from_slice(k.as_bytes());
                head.extend_from_slice(b": ");
                head.extend_from_slice(trim_string(&v));
                head.extend_from_slice(b"\r\n");
            }
        }
        if let Some(d) = date {
            head.extend(format!("Date: {d}\r\n").bytes());
        }
        if let Some(n) = set_cl {
            head.extend(format!("Content-Length: {n}\r\n").bytes());
        }
        for (k, v) in [
            ("Content-Type", set_ct),
            ("Connection", set_conn),
            ("Transfer-Encoding", set_te),
        ] {
            if let Some(v) = v.filter(|v| !v.is_empty()) {
                head.extend(format!("{k}: {v}\r\n").bytes());
            }
        }
        head.extend_from_slice(b"\r\n");
    }
}

enum Comp {
    Gzip(flate2::write::GzEncoder<Vec<u8>>),
    Zstd(Vec<u8>),
}

/// gzhttp's GzipResponseWriter; `enc` None is its NoGzipResponseWriter.
struct Gz {
    enc: Encoding,
    code: Option<u16>,
    buf: Vec<u8>,
    ignore: bool,
    comp: Option<Comp>,
}

impl Gz {
    fn write_header(&mut self, w: &mut Writer<'_>, code: u16) {
        if self.enc == Encoding::None {
            w.write_header(code);
        } else if self.code.is_none() {
            self.code = Some(code);
        }
    }

    fn forward_header(&mut self, w: &mut Writer<'_>) {
        if let Some(code) = self.code.take() {
            w.write_header(code);
        }
    }

    async fn compressed(&mut self, w: &mut Writer<'_>, data: &[u8], end: bool) {
        let out = match self.comp.as_mut() {
            Some(Comp::Gzip(e)) => {
                let _ = e.write_all(data);
                if end {
                    let e = std::mem::replace(
                        e,
                        flate2::write::GzEncoder::new(vec![], flate2::Compression::default()),
                    );
                    e.finish().unwrap_or_default()
                } else {
                    std::mem::take(e.get_mut())
                }
            }
            Some(Comp::Zstd(all)) => {
                all.extend_from_slice(data);
                if !end {
                    return;
                }
                ruzstd::encoding::compress_to_vec(
                    &all[..],
                    ruzstd::encoding::CompressionLevel::Fastest,
                )
            }
            None => return,
        };
        w.write(&out).await;
    }

    async fn start_compression(&mut self, w: &mut Writer<'_>) {
        w.set(
            "Content-Encoding",
            if self.enc == Encoding::Gzip {
                b"gzip"
            } else {
                b"zstd"
            },
        );
        w.del("Content-Length");
        w.del("Accept-Ranges");
        self.forward_header(w);
        if !self.buf.is_empty() {
            self.comp = Some(match self.enc {
                Encoding::Gzip => Comp::Gzip(flate2::write::GzEncoder::new(
                    vec![],
                    flate2::Compression::default(),
                )),
                _ => Comp::Zstd(vec![]),
            });
            let buf = std::mem::take(&mut self.buf);
            self.compressed(w, &buf, false).await;
        }
    }

    async fn start_plain(&mut self, w: &mut Writer<'_>) {
        w.del("No-Gzip-Compression");
        self.forward_header(w);
        self.ignore = true;
        if !self.buf.is_empty() {
            let buf = std::mem::take(&mut self.buf);
            w.write(&buf).await;
        }
    }

    fn content_type(&mut self, w: &mut Writer<'_>) -> String {
        let mut ct = w.get_str("Content-Type");
        if ct.is_empty() && body_allowed(self.code.unwrap_or(w.status)) && !self.buf.is_empty() {
            ct = sniff::detect(&self.buf).into();
            if !w.has("Content-Type") {
                w.set("Content-Type", ct.as_bytes());
            }
        }
        ct
    }

    fn untouched(w: &Writer<'_>) -> bool {
        !w.has("No-Gzip-Compression")
            && w.get_str("Content-Encoding").is_empty()
            && w.get_str("Content-Range").is_empty()
    }

    async fn write(&mut self, w: &mut Writer<'_>, b: &[u8]) {
        if self.enc == Encoding::None || self.ignore {
            return w.write(b).await;
        }
        if self.comp.is_some() {
            return self.compressed(w, b, false).await;
        }
        let add = b.len().min(MIN_SIZE - self.buf.len());
        self.buf.extend_from_slice(&b[..add]);
        let remain = &b[add..];
        if Self::untouched(w) {
            let cl = atoi(&w.get_str("Content-Length"));
            let ct = w.get_str("Content-Type");
            if cl == 0 || cl >= MIN_SIZE as i64 && (ct.is_empty() || compressible(&ct)) {
                if self.buf.len() < MIN_SIZE && cl == 0 {
                    return;
                }
                if cl >= MIN_SIZE as i64 || self.buf.len() >= MIN_SIZE {
                    let ct = self.content_type(w);
                    if compressible(&ct) {
                        self.start_compression(w).await;
                        if !remain.is_empty() {
                            self.compressed(w, remain, false).await;
                        }
                        return;
                    }
                }
            }
        }
        self.start_plain(w).await;
        if !remain.is_empty() {
            w.write(remain).await;
        }
    }

    async fn flush(&mut self, w: &mut Writer<'_>) {
        if self.enc != Encoding::None && self.comp.is_none() && !self.ignore {
            if self.buf.is_empty() {
                return;
            }
            let cl = match atoi(&w.get_str("Content-Length")) {
                0 => MIN_SIZE as i64,
                n => n,
            };
            let ct = self.content_type(w);
            if Self::untouched(w) && cl >= MIN_SIZE as i64 && compressible(&ct) {
                self.start_compression(w).await;
            } else {
                self.start_plain(w).await;
            }
        }
        if let Some(Comp::Gzip(e)) = self.comp.as_mut() {
            let _ = e.flush();
            let out = std::mem::take(e.get_mut());
            w.write(&out).await;
        }
        w.flush().await;
    }

    async fn close(&mut self, w: &mut Writer<'_>) {
        if self.enc == Encoding::None || self.ignore {
            return;
        }
        if self.comp.is_none() {
            let ct = self.content_type(w);
            if self.buf.len() < MIN_SIZE || !Self::untouched(w) || !compressible(&ct) {
                return self.start_plain(w).await;
            }
            self.start_compression(w).await;
        }
        self.compressed(w, &[], true).await;
    }
}

fn atoi(s: &str) -> i64 {
    s.parse().unwrap_or(0)
}

impl Exchange {
    fn writer(&mut self, header: Vec<(String, Vec<Vec<u8>>)>) -> Writer<'_> {
        Writer {
            ex: self,
            header,
            status: 200,
            wrote_header: false,
            content_length: -1,
            written: 0,
            buf: Vec::with_capacity(BUFFER),
            cw_wrote: false,
            chunking: false,
            out: vec![],
            handler_done: false,
            close_after_reply: false,
            limit_hit: false,
            werr: false,
        }
    }

    /// Writes the handler's response; true when the connection may serve another request.
    pub(super) async fn respond(&mut self, response: Response, gz: Option<Encoding>) -> bool {
        self.reply(response, gz, false).await
    }

    async fn reply(&mut self, response: Response, gz: Option<Encoding>, limit_hit: bool) -> bool {
        let (parts, body) = response.into_parts();
        let mut header: Vec<(String, Vec<Vec<u8>>)> = vec![];
        if gz.is_some() {
            header.push(("Vary".into(), vec![b"Accept-Encoding".to_vec()]));
        }
        for (name, value) in &parts.headers {
            let key = canonical(name.as_str().as_bytes());
            match header.iter_mut().find(|(k, _)| *k == key) {
                Some((_, values)) => values.push(value.as_bytes().to_vec()),
                None => header.push((key, vec![value.as_bytes().to_vec()])),
            }
        }
        let mut w = self.writer(header);
        w.limit_hit = limit_hit;
        let mut gz = Gz {
            enc: gz.unwrap_or(Encoding::None),
            code: None,
            buf: vec![],
            ignore: false,
            comp: None,
        };
        gz.write_header(&mut w, parts.status.as_u16());
        let mut body = std::pin::pin!(body);
        loop {
            let frame = match poll_fn(|cx| Poll::Ready(body.as_mut().poll_frame(cx))).await {
                Poll::Ready(frame) => frame,
                Poll::Pending => {
                    gz.flush(&mut w).await;
                    poll_fn(|cx| body.as_mut().poll_frame(cx)).await
                }
            };
            match frame {
                Some(Ok(frame)) => {
                    if let Ok(data) = frame.into_data() {
                        gz.write(&mut w, &data).await;
                    }
                }
                Some(Err(_)) => {
                    w.werr = true;
                    break;
                }
                None => break,
            }
            if w.werr {
                break;
            }
        }
        gz.close(&mut w).await;
        w.finish().await;
        let reuse = w.reuse();
        if !reuse && (w.limit_hit || w.ex.conn.rd.lock().unwrap().body.early_close) {
            close_write_and_wait(&w.ex.conn).await;
        }
        reuse
    }

    /// globalOptionsHandler for `OPTIONS *`.
    pub(super) async fn global_options(&mut self) -> bool {
        let mut limit = false;
        if self.content_length != 0 {
            let mut read = 0u64;
            let conn = self.conn.clone();
            let deadline = self.deadline;
            let _ = tokio::time::timeout_at(
                deadline,
                poll_fn(|cx| {
                    let mut rd = conn.rd.lock().unwrap();
                    loop {
                        match ready!(poll_body(&mut rd, cx, 4096)) {
                            Ok(Some(data)) => {
                                read += data.len() as u64;
                                if read > 4096 {
                                    limit = true;
                                    return Poll::Ready(());
                                }
                            }
                            _ => return Poll::Ready(()),
                        }
                    }
                }),
            )
            .await;
        }
        let mut response = Response::new(Body::empty());
        response
            .headers_mut()
            .insert("content-length", HeaderValue::from_static("0"));
        self.reply(response, None, limit).await
    }
}
