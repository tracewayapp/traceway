//! The settings and conditions documents of a rule, read the way sdkconfig.ParseSettings and
//! ParseConditions read them: Go's decoder (case-insensitive names, unknown fields refused, the
//! first error in document order, a repeated name decoded into what an earlier one left), then
//! Go's validation, then json.Marshal of the result.
use super::*;
use std::sync::LazyLock;

pub enum J {
    Null,
    Bool(bool),
    Num(String),
    Str(String),
    Arr(Vec<J>),
    Obj(Vec<(String, J)>),
}

struct Reader<'a> {
    b: &'a [u8],
    i: usize,
}
impl Reader<'_> {
    fn value_at_null(&mut self) -> bool {
        self.space();
        self.b[self.i..].starts_with(b"null")
    }
    fn space(&mut self) {
        while matches!(self.b.get(self.i), Some(b' ' | b'\t' | b'\n' | b'\r')) {
            self.i += 1
        }
    }
    fn expect(&mut self, c: u8) -> Option<()> {
        self.space();
        (self.b.get(self.i) == Some(&c)).then(|| self.i += 1)
    }
    fn string(&mut self) -> Option<String> {
        self.space();
        let start = self.i;
        if self.b.get(self.i) != Some(&b'"') {
            return None;
        }
        self.i += 1;
        loop {
            match *self.b.get(self.i)? {
                b'\\' => self.i += 2,
                b'"' => break,
                _ => self.i += 1,
            }
        }
        self.i += 1;
        crate::go_json::from_slice(&self.b[start..self.i]).ok()
    }
    fn items<T>(
        &mut self,
        end: u8,
        mut item: impl FnMut(&mut Self) -> Option<T>,
    ) -> Option<Vec<T>> {
        let mut out = vec![];
        self.space();
        if self.b.get(self.i) == Some(&end) {
            self.i += 1;
            return Some(out);
        }
        loop {
            out.push(item(self)?);
            self.space();
            match self.b.get(self.i)? {
                b',' => self.i += 1,
                c if *c == end => {
                    self.i += 1;
                    return Some(out);
                }
                _ => return None,
            }
        }
    }
    fn value(&mut self) -> Option<J> {
        self.space();
        let word = |r: &mut Self, w: &str, v: J| {
            r.b[r.i..].starts_with(w.as_bytes()).then(|| {
                r.i += w.len();
                v
            })
        };
        match *self.b.get(self.i)? {
            b'{' => {
                self.i += 1;
                self.items(b'}', |r| {
                    let k = r.string()?;
                    r.expect(b':')?;
                    Some((k, r.value()?))
                })
                .map(J::Obj)
            }
            b'[' => {
                self.i += 1;
                self.items(b']', Self::value).map(J::Arr)
            }
            b'"' => self.string().map(J::Str),
            b't' => word(self, "true", J::Bool(true)),
            b'f' => word(self, "false", J::Bool(false)),
            b'n' => word(self, "null", J::Null),
            _ => {
                let start = self.i;
                while matches!(
                    self.b.get(self.i),
                    Some(b'0'..=b'9' | b'-' | b'+' | b'.' | b'e' | b'E')
                ) {
                    self.i += 1
                }
                (self.i > start)
                    .then(|| J::Num(String::from_utf8_lossy(&self.b[start..self.i]).into()))
            }
        }
    }
}
/// The members of a request body's top-level object with the length of each value as sent, or
/// the 400 Go's binder answers for a body that is not one.
pub fn members(body: &[u8]) -> Result<Vec<(String, J, usize)>> {
    if gobind::syntax(body).is_some() {
        return Err(super::invalid());
    }
    let body = gobind::readable(body).unwrap_or_else(|| body.to_vec());
    let mut r = Reader { b: &body, i: 0 };
    if r.value_at_null() {
        return Ok(vec![]);
    }
    if r.expect(b'{').is_none() {
        return Err(super::invalid());
    }
    r.items(b'}', |r| {
        let k = r.string()?;
        r.expect(b':')?;
        r.space();
        let start = r.i;
        let v = r.value()?;
        Some((k, v, r.i - start))
    })
    .ok_or_else(super::invalid)
}
/// A string or bool field of the request as Go binds it: null keeps what an earlier name set
/// (or clears a pointer), any other type is a 400.
pub fn scalar(items: &[(String, J, usize)], name: &str, pointer: bool) -> Result<Option<Value>> {
    let mut out = None;
    for (k, v, _) in items {
        if !k.eq_ignore_ascii_case(name) {
            continue;
        }
        out = match v {
            J::Null if pointer => None,
            J::Null => out,
            J::Str(s) if !pointer => Some(json!(s)),
            J::Bool(b) if pointer => Some(json!(b)),
            _ => return Err(super::invalid()),
        }
    }
    Ok(out)
}
pub fn member<'a>(items: &'a [(String, J, usize)], name: &str) -> Option<(&'a J, usize)> {
    items
        .iter()
        .rev()
        .find(|(k, ..)| k.eq_ignore_ascii_case(name))
        .map(|(_, v, n)| (v, *n))
}

#[derive(Clone, Copy)]
enum K {
    Bool,
    Int(&'static str),
    Float,
    Str,
    Mode,
    Any,
    Ptr(&'static str),
    Val(&'static str),
    List(&'static K),
    Map(&'static K),
}
#[derive(Clone, Copy, PartialEq)]
enum O {
    Always,
    Empty,
    Zero,
}
const P: bool = true;
const V: bool = false;
type Field = (&'static str, K, bool, O);
const SIGNAL: K = K::Ptr("SignalSettings");
fn fields(t: &str) -> &'static [Field] {
    match t {
        "Settings" => &[
            ("schemaVersion", K::Int("int"), V, O::Always),
            ("enabled", K::Bool, P, O::Empty),
            ("signals", K::Ptr("Signals"), P, O::Empty),
            ("sessions", K::Ptr("SessionSettings"), P, O::Empty),
            ("replay", K::Ptr("ReplaySettings"), P, O::Empty),
            ("metrics", K::Ptr("MetricsSettings"), P, O::Empty),
            ("buffer", K::Ptr("BufferSettings"), P, O::Empty),
            ("triggers", K::List(&K::Val("Trigger")), V, O::Empty),
            ("captures", K::List(&K::Val("Capture")), V, O::Empty),
            ("limits", K::Ptr("Limits"), P, O::Empty),
        ],
        "Signals" => &[
            ("errors", SIGNAL, P, O::Empty),
            ("messages", SIGNAL, P, O::Empty),
            ("network", SIGNAL, P, O::Empty),
            ("console", SIGNAL, P, O::Empty),
            ("navigation", SIGNAL, P, O::Empty),
            ("userActions", SIGNAL, P, O::Empty),
            ("webVitals", SIGNAL, P, O::Empty),
            ("resourceTiming", SIGNAL, P, O::Empty),
            ("longTasks", SIGNAL, P, O::Empty),
            ("routeTiming", SIGNAL, P, O::Empty),
            ("custom", SIGNAL, P, O::Empty),
        ],
        "SignalSettings" => &[
            ("mode", K::Mode, P, O::Empty),
            ("sampleRate", K::Float, P, O::Empty),
            ("minSeverity", K::Str, P, O::Empty),
        ],
        "SessionSettings" => &[
            ("enabled", K::Bool, P, O::Empty),
            ("baselineSampleRate", K::Float, P, O::Empty),
        ],
        "ReplaySettings" => &[
            ("mode", K::Mode, P, O::Empty),
            ("sessionSampleRate", K::Float, P, O::Empty),
            ("maskAllInputs", K::Bool, P, O::Empty),
            ("captureMode", K::Str, P, O::Empty),
            ("images", K::Str, P, O::Empty),
        ],
        "MetricsSettings" => &[
            ("enabled", K::Bool, P, O::Empty),
            ("sampleRate", K::Float, P, O::Empty),
            ("flushSeconds", K::Int("int"), P, O::Empty),
        ],
        "BufferSettings" => &[
            ("maxBytes", K::Int("int64"), P, O::Empty),
            ("maxAgeSeconds", K::Int("int64"), P, O::Empty),
            ("replayMaxBytes", K::Int("int64"), P, O::Empty),
            ("persist", K::Bool, P, O::Empty),
        ],
        "Trigger" => &[
            ("id", K::Str, V, O::Always),
            ("name", K::Str, P, O::Empty),
            ("enabled", K::Bool, P, O::Empty),
            ("sampleRate", K::Float, P, O::Empty),
            ("cooldownSeconds", K::Float, P, O::Empty),
            ("maxPerSession", K::Int("int"), P, O::Empty),
            ("steps", K::List(&K::Val("TriggerStep")), V, O::Empty),
            ("actions", K::List(&K::Val("TriggerAction")), V, O::Empty),
        ],
        "TriggerStep" => &[
            ("match", K::Ptr("Matcher"), P, O::Always),
            ("withinSeconds", K::Float, P, O::Empty),
            ("count", K::Int("int"), P, O::Empty),
            ("periodSeconds", K::Float, P, O::Empty),
        ],
        "TriggerAction" => &[
            ("type", K::Str, V, O::Always),
            ("lookbackSeconds", K::Float, P, O::Empty),
            ("durationSeconds", K::Float, P, O::Empty),
            ("signals", K::List(&K::Str), V, O::Zero),
            ("replay", K::Bool, P, O::Empty),
            ("eventName", K::Str, V, O::Empty),
            ("attributes", K::Map(&K::Str), V, O::Empty),
        ],
        "Capture" => &[
            ("id", K::Str, V, O::Always),
            ("until", K::Str, V, O::Always),
            ("lookbackSeconds", K::Float, P, O::Empty),
            ("signals", K::List(&K::Str), V, O::Zero),
            ("replay", K::Bool, P, O::Empty),
        ],
        "Limits" => &[
            ("signals", K::Map(&K::Mode), V, O::Empty),
            ("replay", K::Mode, P, O::Empty),
            ("metrics", K::Mode, P, O::Empty),
        ],
        "Matcher" => &[
            ("event", K::Ptr("BrowserEventMatcher"), P, O::Empty),
            ("key", K::Str, V, O::Empty),
            ("op", K::Str, V, O::Empty),
            ("value", K::Any, V, O::Empty),
            ("values", K::List(&K::Any), V, O::Empty),
            ("all", K::List(&K::Ptr("Matcher")), V, O::Empty),
            ("any", K::List(&K::Ptr("Matcher")), V, O::Empty),
            ("not", K::Ptr("Matcher"), P, O::Empty),
        ],
        "BrowserEventMatcher" => &[
            ("type", K::Str, V, O::Always),
            ("value", K::Str, V, O::Always),
            ("mode", K::Str, V, O::Empty),
        ],
        "Conditions" => &[
            ("all", K::List(&K::Val("Condition")), V, O::Empty),
            ("rollout", K::Ptr("Rollout"), P, O::Empty),
        ],
        "Condition" => &[
            ("key", K::Str, V, O::Always),
            ("op", K::Str, V, O::Always),
            ("value", K::Any, V, O::Empty),
            ("values", K::List(&K::Any), V, O::Empty),
        ],
        "Rollout" => &[
            ("percent", K::Float, V, O::Always),
            ("by", K::Str, V, O::Empty),
        ],
        _ => &[],
    }
}
fn type_name(k: K) -> String {
    match k {
        K::Bool => "bool".into(),
        K::Int(n) => n.into(),
        K::Float => "float64".into(),
        K::Str => "string".into(),
        K::Mode => "sdkconfig.Mode".into(),
        K::Any => "interface {}".into(),
        K::Ptr(t) | K::Val(t) => format!("sdkconfig.{t}"),
        K::List(K::Ptr(t)) => format!("[]*sdkconfig.{t}"),
        K::List(e) => format!("[]{}", type_name(*e)),
        K::Map(e) => format!("map[string]{}", type_name(*e)),
    }
}
fn zero(k: K) -> Value {
    match k {
        K::Val(_) => json!({}),
        K::Str => json!(""),
        _ => Value::Null,
    }
}
pub fn go_quote(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\x07' => out.push_str("\\a"),
            '\x08' => out.push_str("\\b"),
            '\x0c' => out.push_str("\\f"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\x0b' => out.push_str("\\v"),
            c if (c as u32) < 0x20 || c == '\x7f' => out.push_str(&format!("\\x{:02x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}
struct Decoder {
    top: &'static str,
}
impl Decoder {
    fn unfit(&self, j: &J, k: K, path: &str, ty: String) -> String {
        let kind = match j {
            J::Num(n) if matches!(k, K::Int(_) | K::Float | K::Any) => format!("number {n}"),
            J::Num(_) => "number".into(),
            J::Bool(_) => "bool".into(),
            J::Str(_) => "string".into(),
            J::Arr(_) => "array".into(),
            _ => "object".into(),
        };
        if path.is_empty() {
            return format!("json: cannot unmarshal {kind} into Go value of type {ty}");
        }
        let last = path.rsplit('.').next().unwrap_or_default();
        let into = if !last.is_empty() && last.bytes().all(|b| b.is_ascii_digit()) {
            ""
        } else {
            "Go struct field "
        };
        format!(
            "json: cannot unmarshal {kind} into {into}{}.{path} of type {ty}",
            self.top
        )
    }
    fn any(&self, j: &J, path: &str) -> std::result::Result<Value, String> {
        Ok(match j {
            J::Null => Value::Null,
            J::Bool(b) => json!(b),
            J::Str(s) => json!(s),
            J::Num(n) => match n.parse::<f64>() {
                Ok(f) if f.is_finite() => number(f),
                _ => return Err(self.unfit(j, K::Float, path, "float64".into())),
            },
            J::Arr(items) => Value::Array(
                items
                    .iter()
                    .enumerate()
                    .map(|(i, x)| self.any(x, &join(path, &i.to_string())))
                    .collect::<std::result::Result<_, _>>()?,
            ),
            J::Obj(items) => {
                let mut out = serde_json::Map::new();
                for (k, x) in items {
                    out.insert(k.clone(), self.any(x, &join(path, k))?);
                }
                Value::Object(out)
            }
        })
    }
    fn value(&self, k: K, j: &J, old: Value, path: &str) -> std::result::Result<Value, String> {
        let unfit = || self.unfit(j, k, path, type_name(k));
        Ok(match (k, j) {
            (K::Any, _) => self.any(j, path)?,
            (K::Bool, J::Bool(b)) => json!(b),
            (K::Int(_), J::Num(n)) => json!(n.parse::<i64>().map_err(|_| unfit())?),
            (K::Float, J::Num(n)) => number(
                n.parse::<f64>()
                    .ok()
                    .filter(|f| f.is_finite())
                    .ok_or_else(unfit)?,
            ),
            (K::Str | K::Mode, J::Str(s)) => json!(s),
            (K::Ptr(t) | K::Val(t), J::Obj(items)) => {
                let old = if old.is_object() { old } else { json!({}) };
                self.object(t, items, old, path)?
            }
            (K::List(e), J::Arr(items)) => {
                let old = old.as_array().cloned().unwrap_or_default();
                let mut out = vec![];
                for (i, item) in items.iter().enumerate() {
                    let previous = old.get(i).cloned().unwrap_or_else(|| zero(*e));
                    out.push(match item {
                        J::Null if matches!(e, K::Ptr(_) | K::Any) => Value::Null,
                        J::Null => previous,
                        item => self.value(*e, item, previous, &join(path, &i.to_string()))?,
                    })
                }
                Value::Array(out)
            }
            (K::Map(e), J::Obj(items)) => {
                let mut out = old.as_object().cloned().unwrap_or_default();
                for (key, item) in items {
                    let v = match item {
                        J::Null => zero(*e),
                        item => self.value(*e, item, zero(*e), &join(path, key))?,
                    };
                    out.insert(key.clone(), v);
                }
                Value::Object(out)
            }
            (_, J::Null) => old,
            _ => return Err(unfit()),
        })
    }
    fn object(
        &self,
        t: &str,
        items: &[(String, J)],
        mut out: Value,
        path: &str,
    ) -> std::result::Result<Value, String> {
        let list = fields(t);
        for (key, item) in items {
            let Some(&(name, kind, pointer, _)) = list
                .iter()
                .find(|f| f.0 == key)
                .or_else(|| list.iter().find(|f| f.0.eq_ignore_ascii_case(key)))
            else {
                return Err(format!("json: unknown field {}", go_quote(key)));
            };
            if matches!(item, J::Null) {
                if pointer || matches!(kind, K::Any | K::List(_) | K::Map(_)) {
                    out.as_object_mut().unwrap().shift_remove(name);
                }
                continue;
            }
            let old = out.get(name).cloned().unwrap_or(Value::Null);
            out[name] = self.value(kind, item, old, &join(path, key))?;
        }
        Ok(out)
    }
}
fn join(path: &str, key: &str) -> String {
    if path.is_empty() {
        key.into()
    } else {
        format!("{path}.{key}")
    }
}
fn number(f: f64) -> Value {
    if f.fract() == 0. && f.abs() < 1e15 && !(f == 0. && f.is_sign_negative()) {
        json!(f as i64)
    } else {
        json!(f)
    }
}
fn marshal(k: K, v: &Value) -> Value {
    match (k, v) {
        (K::Ptr(t) | K::Val(t), Value::Object(o)) => {
            let mut out = serde_json::Map::new();
            for &(name, kind, pointer, omit) in fields(t) {
                let value = o.get(name).filter(|v| !v.is_null());
                let empty = match value {
                    None => true,
                    Some(Value::String(s)) => s.is_empty() && !pointer,
                    Some(Value::Array(a)) => a.is_empty() && omit == O::Empty,
                    Some(Value::Object(m)) => m.is_empty() && matches!(kind, K::Map(_)),
                    _ => false,
                };
                if empty && omit != O::Always {
                    continue;
                }
                let value = match (value, kind) {
                    (Some(v), _) => marshal(kind, v),
                    (None, K::Str) if !pointer => json!(""),
                    (None, K::Int(_) | K::Float) if !pointer => json!(0),
                    _ => Value::Null,
                };
                out.insert(name.into(), value);
            }
            Value::Object(out)
        }
        (K::List(e), Value::Array(a)) => Value::Array(a.iter().map(|x| marshal(*e, x)).collect()),
        (K::Map(e), Value::Object(o)) => {
            let sorted = o.iter().collect::<std::collections::BTreeMap<_, _>>();
            Value::Object(
                sorted
                    .into_iter()
                    .map(|(k, x)| (k.clone(), marshal(*e, x)))
                    .collect(),
            )
        }
        _ => v.clone(),
    }
}
fn decode(top: &'static str, j: &J) -> std::result::Result<Value, String> {
    let d = Decoder { top };
    match j {
        J::Null => Ok(json!({})),
        J::Obj(items) => d.object(top, items, json!({}), ""),
        j => Err(d.unfit(j, K::Ptr(top), "", format!("sdkconfig.{top}"))),
    }
}

fn invalid(m: String) -> Error {
    validation(&m)
}
fn set<'a>(v: &'a Value, k: &str) -> Option<&'a Value> {
    v.get(k).filter(|v| !v.is_null())
}
fn float(v: &Value, k: &str) -> Option<f64> {
    set(v, k).and_then(Value::as_f64)
}
fn rate(v: &Value, k: &str) -> bool {
    float(v, k).is_none_or(|r| (0.0..=1.).contains(&r))
}
fn duration(d: Option<f64>) -> bool {
    d.is_some_and(|d| d > 0. && d <= 86400.)
}
fn one_of(v: &Value, k: &str, allowed: &[&str]) -> bool {
    set(v, k).is_none_or(|m| allowed.iter().any(|a| m == a))
}
const MODES: &[&str] = &["off", "buffer", "stream"];
const SIGNAL_NAMES: &[&str] = &[
    "errors",
    "messages",
    "network",
    "console",
    "navigation",
    "userActions",
    "webVitals",
    "resourceTiming",
    "longTasks",
    "routeTiming",
    "custom",
];

pub fn settings(raw: Option<(&J, usize)>) -> Result<Value> {
    let Some((j, size)) = raw else {
        return Ok(json!({"schemaVersion":1}));
    };
    if size > 16384 {
        return Err(validation("settings must be at most 16384 bytes"));
    }
    let mut s = decode("Settings", j)
        .map_err(|e| invalid(format!("settings are not a valid document: {e}")))?;
    if set(&s, "schemaVersion").is_none_or(|v| v == 0) {
        s["schemaVersion"] = json!(1)
    }
    validate_settings(&s).map_err(invalid)?;
    let out = marshal(K::Ptr("Settings"), &s);
    if policy::render("settings", &out).len() > 16384 {
        return Err(validation("settings must be at most 16384 bytes"));
    }
    Ok(out)
}
pub fn settings_value(v: &Value) -> Result<Value> {
    let bytes = serde_json::to_vec(v).map_err(internal)?;
    let j = Reader { b: &bytes, i: 0 }
        .value()
        .ok_or_else(invalid_body)?;
    settings(Some((&j, bytes.len())))
}
fn invalid_body() -> Error {
    super::invalid()
}
fn validate_settings(s: &Value) -> std::result::Result<(), String> {
    if s["schemaVersion"] != 1 {
        return Err("schemaVersion must be 1".into());
    }
    if set(s, "limits").is_some() {
        return Err("limits come from the organization's plan and cannot be part of a rule".into());
    }
    if !array(&s["captures"]).is_empty() {
        return Err("captures are created from the dashboard and cannot be part of a rule".into());
    }
    if let Some(signals) = set(s, "signals") {
        for name in SIGNAL_NAMES {
            let Some(sig) = set(signals, name) else {
                continue;
            };
            if !one_of(sig, "mode", MODES) {
                return Err(format!("signals.{name}.mode must be off, buffer or stream"));
            }
            if !rate(sig, "sampleRate") {
                return Err(format!("signals.{name}.sampleRate must be between 0 and 1"));
            }
            if !one_of(
                sig,
                "minSeverity",
                &["trace", "debug", "info", "warn", "error", "fatal"],
            ) {
                return Err(format!(
                    "signals.{name}.minSeverity must be one of trace, debug, info, warn, error, fatal"
                ));
            }
        }
    }
    if set(s, "sessions").is_some_and(|v| !rate(v, "baselineSampleRate")) {
        return Err("sessions.baselineSampleRate must be between 0 and 1".into());
    }
    if let Some(r) = set(s, "replay") {
        if !one_of(r, "mode", MODES) {
            return Err("replay.mode must be off, buffer or stream".into());
        }
        if !rate(r, "sessionSampleRate") {
            return Err("replay.sessionSampleRate must be between 0 and 1".into());
        }
        if !one_of(r, "captureMode", &["video", "wireframe"]) {
            return Err("replay.captureMode must be video or wireframe".into());
        }
        if !one_of(r, "images", &["off", "wifi", "always"]) {
            return Err("replay.images must be off, wifi or always".into());
        }
    }
    if let Some(m) = set(s, "metrics") {
        if !rate(m, "sampleRate") || float(m, "sampleRate").is_some_and(|r| r > 0. && r < 0.001) {
            return Err("metrics.sampleRate must be 0 or between 0.001 and 1".into());
        }
        if set(m, "flushSeconds")
            .and_then(Value::as_i64)
            .is_some_and(|f| !(30..=3600).contains(&f))
        {
            return Err("metrics.flushSeconds must be between 30 and 3600".into());
        }
    }
    if let Some(b) = set(s, "buffer") {
        for name in ["maxBytes", "replayMaxBytes"] {
            if set(b, name)
                .and_then(Value::as_i64)
                .is_some_and(|v| v <= 0 || v > 64 << 20)
            {
                return Err(format!("buffer.{name} must be between 1 and 67108864"));
            }
        }
        if set(b, "maxAgeSeconds")
            .and_then(Value::as_i64)
            .is_some_and(|v| v <= 0 || v > 86400)
        {
            return Err("buffer.maxAgeSeconds must be between 1 and 86400".into());
        }
    }
    let triggers = array(&s["triggers"]);
    if triggers.len() > 20 {
        return Err("a rule may define at most 20 triggers".into());
    }
    let mut seen = std::collections::HashSet::new();
    for (i, t) in triggers.iter().enumerate() {
        trigger(t).map_err(|e| format!("triggers[{i}]: {e}"))?;
        let id = text(t, "id");
        if !seen.insert(id) {
            return Err(format!("triggers[{i}]: duplicate id {}", go_quote(id)));
        }
    }
    Ok(())
}
fn trigger(t: &Value) -> std::result::Result<(), String> {
    let id = text(t, "id");
    if id.is_empty()
        || id.len() > 64
        || !id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
    {
        return Err("id must be 1-64 letters, digits, '.', '_' or '-'".into());
    }
    if !rate(t, "sampleRate") {
        return Err("sampleRate must be between 0 and 1".into());
    }
    if float(t, "cooldownSeconds").is_some_and(|c| !(0.0..=86400.).contains(&c)) {
        return Err("cooldownSeconds must be between 0 and 86400".into());
    }
    if set(t, "maxPerSession")
        .and_then(Value::as_i64)
        .is_some_and(|m| m < 0)
    {
        return Err("maxPerSession must not be negative".into());
    }
    let steps = array(&t["steps"]);
    if steps.len() > 5 {
        return Err("at most 5 steps".into());
    }
    for (i, step) in steps.iter().enumerate() {
        let Some(m) = set(step, "match") else {
            return Err(format!("steps[{i}].match is required"));
        };
        matcher(m, 0, &mut 0).map_err(|e| format!("steps[{i}].match: {e}"))?;
        if set(step, "withinSeconds").is_some() && !duration(float(step, "withinSeconds")) {
            return Err(format!(
                "steps[{i}].withinSeconds must be between 1 and 86400"
            ));
        }
        if set(step, "count")
            .and_then(Value::as_i64)
            .is_some_and(|c| !(1..=1000).contains(&c))
        {
            return Err(format!("steps[{i}].count must be between 1 and 1000"));
        }
        if set(step, "periodSeconds").is_some()
            && (set(step, "count").is_none() || !duration(float(step, "periodSeconds")))
        {
            return Err(format!(
                "steps[{i}].periodSeconds needs a count and must be between 1 and 86400"
            ));
        }
    }
    let actions = array(&t["actions"]);
    if actions.len() > 5 {
        return Err("at most 5 actions".into());
    }
    if steps.is_empty() != actions.is_empty() {
        return Err(
            "steps and actions are given together, or neither to patch an existing trigger".into(),
        );
    }
    for (i, a) in actions.iter().enumerate() {
        action(a).map_err(|e| format!("actions[{i}]: {e}"))?;
    }
    Ok(())
}
fn action(a: &Value) -> std::result::Result<(), String> {
    if !array(&a["signals"])
        .iter()
        .all(|s| *s == "*" || SIGNAL_NAMES.iter().any(|n| s == n))
    {
        return Err("signals may name errors, messages, network, console, navigation, userActions, webVitals, resourceTiming, longTasks, routeTiming, custom or *".into());
    }
    let kind = text(a, "type");
    match kind {
        "flush" if !duration(float(a, "lookbackSeconds")) => {
            Err("flush needs lookbackSeconds between 1 and 86400".into())
        }
        "stream" | "startReplay" if !duration(float(a, "durationSeconds")) => {
            Err(format!("{kind} needs durationSeconds between 1 and 86400"))
        }
        "capture" if !duration(float(a, "durationSeconds")) => {
            Err("capture needs durationSeconds between 1 and 86400".into())
        }
        "capture"
            if set(a, "lookbackSeconds").is_some() && !duration(float(a, "lookbackSeconds")) =>
        {
            Err("capture lookbackSeconds must be between 1 and 86400".into())
        }
        "emit" if text(a, "eventName").is_empty() || text(a, "eventName").len() > 128 => {
            Err("emit needs an eventName of at most 128 characters".into())
        }
        "flush" | "stream" | "startReplay" | "capture" | "emit" => Ok(()),
        _ => Err("type must be flush, stream, startReplay, capture or emit".into()),
    }
}
static SELECTOR: LazyLock<regex::Regex> = LazyLock::new(|| {
    let space = r"[\t\n\f\r ]";
    let ident = r"(?:-?[A-Za-z_]|--)[A-Za-z0-9_-]*";
    let atom =
        format!(r#"(?:[.#]{ident}|\[{ident}(?:[~|^$*]?=(?:"[^"\r\n]*"|'[^'\r\n]*'|{ident}))?\])"#);
    let compound = format!(r"(?:(?:[A-Za-z][A-Za-z0-9_-]*|\*){atom}*|{atom}+)");
    regex::Regex::new(&format!(
        r"^{space}*{compound}(?:(?:{space}*[>+~]{space}*|{space}+){compound})*{space}*$"
    ))
    .unwrap()
});
fn matcher(m: &Value, depth: usize, nodes: &mut usize) -> std::result::Result<(), String> {
    *nodes += 1;
    if depth > 8 || *nodes > 50 {
        return Err("matcher is nested too deeply or has too many conditions".into());
    }
    let mut forms = 0;
    if set(m, "event").is_some() {
        forms += 1
    }
    if !text(m, "key").is_empty() || !text(m, "op").is_empty() {
        forms += 1
    }
    for list in ["all", "any"] {
        if let Some(set) = set(m, list) {
            if array(set).is_empty() {
                return Err("all and any need at least one matcher".into());
            }
            forms += 1
        }
    }
    if set(m, "not").is_some() {
        forms += 1
    }
    if forms != 1 {
        return Err("a matcher is a condition (key, op) or exactly one of all, any, not".into());
    }
    for list in ["all", "any"] {
        for child in array(&m[list]) {
            if child.is_null() {
                return Err("matcher lists cannot contain null".into());
            }
            matcher(child, depth + 1, nodes)?
        }
    }
    if let Some(e) = set(m, "event") {
        let value = text(e, "value");
        if value.is_empty() || value.len() > 256 || value.trim().is_empty() {
            return Err("event value must be 1-256 characters".into());
        }
        if !matches!(text(e, "mode"), "" | "exact" | "contains") {
            return Err("event mode must be exact or contains".into());
        }
        return match text(e, "type") {
            "click" | "hover" => {
                if value.contains([':', ',', '\\']) || !SELECTOR.is_match(value) {
                    return Err("selectors support tags, ids, classes, attributes and combinators, without pseudo-classes or selector lists; quote an attribute value that is not a name, e.g. [data-step=\"2\"]".into());
                }
                Ok(())
            }
            "navigation" => {
                if !value.starts_with('/') || value.contains(['?', '#', '*']) {
                    return Err(
                        "navigation uses a pathname with optional {parameter} segments".into(),
                    );
                }
                for segment in value.split('/') {
                    let parameter = segment
                        .strip_prefix('{')
                        .and_then(|s| s.strip_suffix('}'))
                        .is_some_and(|name| {
                            name.bytes()
                                .next()
                                .is_some_and(|b| b.is_ascii_alphabetic() || b == b'_')
                                && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_')
                        });
                    if segment.contains(['{', '}']) && !parameter {
                        return Err("invalid route parameter".into());
                    }
                }
                Ok(())
            }
            "log" => Ok(()),
            _ => Err("event type must be click, hover, navigation or log".into()),
        };
    }
    if let Some(not) = set(m, "not") {
        return matcher(not, depth + 1, nodes);
    }
    if set(m, "all").is_some() || set(m, "any").is_some() {
        return Ok(());
    }
    if text(m, "key").is_empty() {
        return Err("a condition needs a key".into());
    }
    condition(m)
}
fn condition(c: &Value) -> std::result::Result<(), String> {
    let op = text(c, "op");
    if text(c, "key").len() > 128 {
        return Err("key must be at most 128 characters".into());
    }
    const OPS: &[&str] = &[
        "eq",
        "neq",
        "in",
        "not_in",
        "contains",
        "icontains",
        "starts_with",
        "glob",
        "exists",
        "not_exists",
        "gt",
        "gte",
        "lt",
        "lte",
        "version",
    ];
    if !OPS.contains(&op) {
        return Err(format!(
            "op {} is not one of eq, neq, in, not_in, contains, icontains, starts_with, glob, exists, not_exists, gt, gte, lt, lte, version",
            go_quote(op)
        ));
    }
    let values = array(&c["values"]);
    if values.len() > 100 {
        return Err("at most 100 values".into());
    }
    if values.iter().any(Value::is_null) {
        return Err("values cannot contain null".into());
    }
    for v in std::iter::once(&c["value"]).chain(values) {
        match v {
            Value::String(s) if s.len() > 256 => {
                return Err("values must be at most 256 characters".into());
            }
            Value::Array(_) | Value::Object(_) => {
                return Err("values must be strings, numbers or booleans".into());
            }
            _ => {}
        }
    }
    match op {
        "in" | "not_in" if values.is_empty() => Err(format!("{op} needs values")),
        "in" | "not_in" | "exists" | "not_exists" => Ok(()),
        _ if c["value"].is_null() => Err(format!("{op} needs a value")),
        _ => Ok(()),
    }
}
const NUMERIC: &[&str] = &["gt", "gte", "lt", "lte"];
pub fn conditions(raw: Option<(&J, usize)>) -> Result<Value> {
    let Some((j, _)) = raw else {
        return Ok(json!({}));
    };
    let mut c = decode("Conditions", j)
        .map_err(|e| invalid(format!("conditions are not a valid document: {e}")))?;
    let all = array(&c["all"]);
    if all.len() > 20 {
        return Err(validation("a rule may have at most 20 conditions"));
    }
    for (i, cond) in all.iter().enumerate() {
        if text(cond, "key").is_empty() {
            return Err(invalid(format!("conditions[{i}].key is required")));
        }
        condition(cond).map_err(|e| invalid(format!("conditions[{i}]: {e}")))?;
        let op = text(cond, "op");
        if NUMERIC.contains(&op) && number_value(&cond["value"]).is_none() {
            return Err(invalid(format!("conditions[{i}]: {op} needs a number")));
        }
    }
    if let Some(r) = set(&c, "rollout") {
        if float(r, "percent").is_some_and(|p| !(0.0..=100.).contains(&p)) {
            return Err(validation("rollout.percent must be between 0 and 100"));
        }
        if text(r, "by").len() > 128 {
            return Err(validation("rollout.by must be at most 128 characters"));
        }
    }
    if let Some(all) = c.get_mut("all").and_then(Value::as_array_mut) {
        for cond in all {
            if let Some(n) = NUMERIC
                .contains(&text(cond, "op"))
                .then(|| number_value(&cond["value"]))
                .flatten()
            {
                cond["value"] = number(n)
            }
        }
    }
    Ok(marshal(K::Ptr("Conditions"), &c))
}
/// sdkconfig's numberValue: a JSON number, or a string holding a finite one.
pub fn number_value(v: &Value) -> Option<f64> {
    match v {
        Value::Number(n) => n.as_f64(),
        Value::String(s) => parse_float(s.trim()).filter(|f| f.is_finite()),
        _ => None,
    }
}
fn underscores_ok(s: &str) -> bool {
    let b = s.trim_start_matches(['+', '-']).as_bytes();
    let (mut saw, mut i, mut hex) = (b'^', 0, false);
    if b.len() >= 2 && b[0] == b'0' && matches!(b[1].to_ascii_lowercase(), b'b' | b'o' | b'x') {
        (i, saw, hex) = (2, b'0', b[1].eq_ignore_ascii_case(&b'x'));
    }
    while i < b.len() {
        let c = b[i];
        if c.is_ascii_digit() || hex && c.is_ascii_hexdigit() {
            saw = b'0'
        } else if c == b'_' {
            if saw != b'0' {
                return false;
            }
            saw = b'_'
        } else {
            if saw == b'_' {
                return false;
            }
            saw = b'!'
        }
        i += 1
    }
    saw != b'_'
}
/// Go's strconv.ParseFloat(s, 64): `None` for a syntax or range error.
pub fn parse_float(s: &str) -> Option<f64> {
    let (sign, body) = match s.as_bytes().first() {
        Some(b'-') => (-1., &s[1..]),
        Some(b'+') => (1., &s[1..]),
        _ => (1., s),
    };
    if body.eq_ignore_ascii_case("inf") || body.eq_ignore_ascii_case("infinity") {
        return Some(sign * f64::INFINITY);
    }
    if s.eq_ignore_ascii_case("nan") {
        return Some(f64::NAN);
    }
    if s.contains('_') && !underscores_ok(s) {
        return None;
    }
    let body = body.replace('_', "");
    let hex = body.len() >= 2 && body[..2].eq_ignore_ascii_case("0x");
    let value = if hex {
        let (mantissa, exponent) = body[2..].split_once(['p', 'P'])?;
        let (whole, fraction) = mantissa.split_once('.').unwrap_or((mantissa, ""));
        if whole.is_empty() && fraction.is_empty()
            || !whole
                .bytes()
                .chain(fraction.bytes())
                .all(|b| b.is_ascii_hexdigit())
        {
            return None;
        }
        let digits = format!("{whole}{fraction}");
        let m = digits.bytes().fold(0f64, |m, b| {
            m * 16. + (b as char).to_digit(16).unwrap() as f64
        });
        let e: i32 = exponent
            .strip_prefix('+')
            .unwrap_or(exponent)
            .parse()
            .ok()
            .filter(|_| exponent.bytes().last().is_some_and(|b| b.is_ascii_digit()))?;
        m * 2f64.powi(e - 4 * fraction.len() as i32)
    } else {
        let b = body.as_bytes();
        let mut i = 0;
        let mut digits = 0;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
            digits += 1
        }
        if b.get(i) == Some(&b'.') {
            i += 1;
            while i < b.len() && b[i].is_ascii_digit() {
                i += 1;
                digits += 1
            }
        }
        if digits == 0 {
            return None;
        }
        if matches!(b.get(i), Some(b'e' | b'E')) {
            i += 1;
            if matches!(b.get(i), Some(b'+' | b'-')) {
                i += 1
            }
            let start = i;
            while i < b.len() && b[i].is_ascii_digit() {
                i += 1
            }
            if i == start {
                return None;
            }
        }
        if i != b.len() {
            return None;
        }
        body.parse::<f64>().ok()?
    };
    value.is_finite().then_some(sign * value)
}

#[cfg(test)]
mod tests {
    #[test]
    fn go_parse_float() {
        for (s, want) in [
            ("12", Some(12.)),
            ("1_000", Some(1000.)),
            ("1__0", None),
            ("0x1p4", Some(16.)),
            ("0x10", None),
            ("+5", Some(5.)),
            (".5", Some(0.5)),
            ("5.", Some(5.)),
            ("1e400", None),
            ("1e", None),
            ("abc", None),
        ] {
            assert_eq!(super::parse_float(s), want, "{s}");
        }
        assert!(super::parse_float("Inf").unwrap().is_infinite());
        assert!(super::parse_float("NaN").unwrap().is_nan());
    }
}
