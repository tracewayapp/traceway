//! What an SDK may be told to record and upload: the settings of a rule, and the document a client
//! gets, whose bytes it acknowledges by their hash.

use std::collections::{BTreeMap, HashSet};

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::matcher::Matcher;
use crate::{
    error::{Result, internal, validation},
    ext::Permission,
    json::{canonical, or_default},
};

const MAX_SIZE: usize = 16384;
const DAY: f64 = 86400.;

type Check<T = ()> = std::result::Result<T, String>;

fn is_none<T>(value: &Option<T>) -> bool {
    value.is_none()
}

/// The settings of a rule. The order of the fields is part of the document's hash.
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
pub struct Settings {
    schema_version: i64,
    #[serde(skip_serializing_if = "is_none")]
    enabled: Option<bool>,
    #[serde(skip_serializing_if = "is_none")]
    signals: Option<BTreeMap<Signal, SignalSettings>>,
    #[serde(skip_serializing_if = "is_none")]
    sessions: Option<Sessions>,
    #[serde(skip_serializing_if = "is_none")]
    replay: Option<Replay>,
    #[serde(skip_serializing_if = "is_none")]
    metrics: Option<Metrics>,
    #[serde(skip_serializing_if = "is_none")]
    buffer: Option<Buffer>,
    #[serde(deserialize_with = "or_default", skip_serializing_if = "Vec::is_empty")]
    triggers: Vec<Trigger>,
    /// Read only to refuse them with a reason: the server writes both.
    #[serde(deserialize_with = "or_default", skip_serializing)]
    captures: Vec<Value>,
    #[serde(skip_serializing)]
    limits: Option<Value>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Signal {
    Errors,
    Messages,
    Network,
    Console,
    Navigation,
    UserActions,
    WebVitals,
    ResourceTiming,
    LongTasks,
    RouteTiming,
    Custom,
}

impl Signal {
    const ALL: [Self; 11] = [
        Self::Errors,
        Self::Messages,
        Self::Network,
        Self::Console,
        Self::Navigation,
        Self::UserActions,
        Self::WebVitals,
        Self::ResourceTiming,
        Self::LongTasks,
        Self::RouteTiming,
        Self::Custom,
    ];

    fn name(self) -> &'static str {
        match self {
            Self::Errors => "errors",
            Self::Messages => "messages",
            Self::Network => "network",
            Self::Console => "console",
            Self::Navigation => "navigation",
            Self::UserActions => "userActions",
            Self::WebVitals => "webVitals",
            Self::ResourceTiming => "resourceTiming",
            Self::LongTasks => "longTasks",
            Self::RouteTiming => "routeTiming",
            Self::Custom => "custom",
        }
    }
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct SignalSettings {
    #[serde(skip_serializing_if = "is_none")]
    mode: Option<String>,
    #[serde(skip_serializing_if = "is_none")]
    sample_rate: Option<f64>,
    #[serde(skip_serializing_if = "is_none")]
    min_severity: Option<String>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Sessions {
    #[serde(skip_serializing_if = "is_none")]
    enabled: Option<bool>,
    #[serde(skip_serializing_if = "is_none")]
    baseline_sample_rate: Option<f64>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Replay {
    #[serde(skip_serializing_if = "is_none")]
    mode: Option<String>,
    #[serde(skip_serializing_if = "is_none")]
    session_sample_rate: Option<f64>,
    #[serde(skip_serializing_if = "is_none")]
    mask_all_inputs: Option<bool>,
    #[serde(skip_serializing_if = "is_none")]
    capture_mode: Option<String>,
    #[serde(skip_serializing_if = "is_none")]
    images: Option<String>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Metrics {
    #[serde(skip_serializing_if = "is_none")]
    enabled: Option<bool>,
    #[serde(skip_serializing_if = "is_none")]
    sample_rate: Option<f64>,
    #[serde(skip_serializing_if = "is_none")]
    flush_seconds: Option<i64>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Buffer {
    #[serde(skip_serializing_if = "is_none")]
    max_bytes: Option<i64>,
    #[serde(skip_serializing_if = "is_none")]
    max_age_seconds: Option<i64>,
    #[serde(skip_serializing_if = "is_none")]
    replay_max_bytes: Option<i64>,
    #[serde(skip_serializing_if = "is_none")]
    persist: Option<bool>,
}

/// Actions a client takes once it has seen the steps. One without either patches an earlier trigger
/// of the same id.
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Trigger {
    id: String,
    #[serde(skip_serializing_if = "is_none")]
    name: Option<String>,
    #[serde(skip_serializing_if = "is_none")]
    enabled: Option<bool>,
    #[serde(skip_serializing_if = "is_none")]
    sample_rate: Option<f64>,
    #[serde(skip_serializing_if = "is_none")]
    cooldown_seconds: Option<f64>,
    #[serde(skip_serializing_if = "is_none")]
    max_per_session: Option<i64>,
    #[serde(deserialize_with = "or_default", skip_serializing_if = "Vec::is_empty")]
    steps: Vec<Step>,
    #[serde(deserialize_with = "or_default", skip_serializing_if = "Vec::is_empty")]
    actions: Vec<Action>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
pub struct Step {
    #[serde(rename = "match")]
    pub matcher: Option<Matcher>,
    #[serde(skip_serializing_if = "is_none")]
    within_seconds: Option<f64>,
    #[serde(skip_serializing_if = "is_none")]
    count: Option<i64>,
    #[serde(skip_serializing_if = "is_none")]
    period_seconds: Option<f64>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Action {
    #[serde(rename = "type")]
    kind: String,
    #[serde(skip_serializing_if = "is_none")]
    lookback_seconds: Option<f64>,
    #[serde(skip_serializing_if = "is_none")]
    duration_seconds: Option<f64>,
    /// An SDK takes a missing list for every signal and an empty one for none.
    #[serde(skip_serializing_if = "is_none")]
    signals: Option<Vec<String>>,
    #[serde(skip_serializing_if = "is_none")]
    replay: Option<bool>,
    #[serde(skip_serializing_if = "String::is_empty")]
    event_name: String,
    #[serde(skip_serializing_if = "BTreeMap::is_empty")]
    attributes: BTreeMap<String, String>,
}

/// What a client gets: the settings of every rule that matches it, and what only the server adds.
#[derive(Serialize)]
pub struct ClientSettings {
    #[serde(flatten)]
    settings: Settings,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub captures: Vec<ClientCapture>,
    #[serde(skip_serializing_if = "is_none")]
    limits: Option<Limits>,
}

#[derive(Serialize)]
pub struct ClientCapture {
    pub id: String,
    pub until: String,
    #[serde(flatten)]
    pub actions: CaptureActions,
}

/// What a capture does on the clients it matches.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CaptureActions {
    #[serde(skip_serializing_if = "is_none")]
    pub lookback_seconds: Option<f64>,
    #[serde(skip_serializing_if = "is_none")]
    pub signals: Option<Vec<String>>,
    #[serde(skip_serializing_if = "is_none")]
    pub replay: Option<bool>,
}

/// Ceilings no trigger or capture of the client lifts.
#[derive(Default, Serialize)]
struct Limits {
    #[serde(skip_serializing_if = "BTreeMap::is_empty")]
    signals: BTreeMap<&'static str, &'static str>,
    #[serde(skip_serializing_if = "is_none")]
    replay: Option<&'static str>,
    #[serde(skip_serializing_if = "is_none")]
    metrics: Option<&'static str>,
}

impl Settings {
    /// The settings a rule is saved with, and the text they are stored as.
    pub fn parse(document: Option<Value>) -> Result<String> {
        let invalid = |e| validation(&format!("settings are not a valid document: {e}"));
        let mut settings: Self =
            serde_json::from_value(document.unwrap_or_else(|| json!({}))).map_err(invalid)?;
        if settings.schema_version == 0 {
            settings.schema_version = 1;
        }
        settings.check().map_err(|e| validation(&e))?;
        let text = canonical(&settings).map_err(internal)?;
        if text.len() > MAX_SIZE {
            return Err(validation(&format!(
                "settings must be at most {MAX_SIZE} bytes"
            )));
        }
        Ok(text)
    }

    fn check(&self) -> Check {
        if self.schema_version != 1 {
            return Err("schemaVersion must be 1".into());
        }
        if self.limits.is_some() {
            return Err(
                "limits come from the organization's plan and cannot be part of a rule".into(),
            );
        }
        if !self.captures.is_empty() {
            return Err(
                "captures are created from the dashboard and cannot be part of a rule".into(),
            );
        }
        for (signal, settings) in self.signals.iter().flatten() {
            settings
                .check()
                .map_err(|e| format!("signals.{}.{e}", signal.name()))?;
        }
        if let Some(sessions) = &self.sessions {
            check_rate("sessions.baselineSampleRate", sessions.baseline_sample_rate)?;
        }
        if let Some(replay) = &self.replay {
            replay.check()?;
        }
        if let Some(metrics) = &self.metrics {
            metrics.check()?;
        }
        if let Some(buffer) = &self.buffer {
            buffer.check()?;
        }
        if self.triggers.len() > 20 {
            return Err("a rule may define at most 20 triggers".into());
        }
        let mut ids = HashSet::new();
        for (i, trigger) in self.triggers.iter().enumerate() {
            trigger.check().map_err(|e| format!("triggers[{i}]: {e}"))?;
            if !ids.insert(&trigger.id) {
                return Err(format!("triggers[{i}]: duplicate id {:?}", trigger.id));
            }
        }
        Ok(())
    }
}

/// Puts the settings of a rule over those of the rules before it: what a later rule leaves out
/// stays, a trigger is patched by its id, and any other list is replaced.
pub fn overlay(settings: &mut Value, rule: Value) {
    let Value::Object(rule) = rule else { return };
    for (key, value) in rule.into_iter().filter(|(_, value)| !value.is_null()) {
        match (&mut settings[&key], value) {
            (Value::Array(triggers), Value::Array(patches)) if key == "triggers" => {
                for patch in patches {
                    match triggers.iter_mut().find(|t| t["id"] == patch["id"]) {
                        Some(trigger) => overlay(trigger, patch),
                        None => triggers.push(patch),
                    }
                }
            }
            (current @ Value::Object(_), value @ Value::Object(_)) => overlay(current, value),
            (current, value) => *current = value,
        }
    }
}

impl ClientSettings {
    /// `settings` without what the organization's plan would drop on arrival.
    pub fn new(mut settings: Settings, allowed: Permission) -> Self {
        let off = "off";
        let mut limits = Limits::default();
        if !allowed.replay {
            settings.replay.get_or_insert_default().mode = Some(off.into());
            limits.replay = Some(off);
        }
        if !allowed.data {
            settings.metrics.get_or_insert_default().enabled = Some(false);
            limits.metrics = Some(off);
        }
        for signal in Signal::ALL {
            let kept = match signal {
                Signal::Errors | Signal::Messages => allowed.exceptions,
                _ => allowed.data,
            };
            if !kept {
                let signals = settings.signals.get_or_insert_default();
                signals.entry(signal).or_default().mode = Some(off.into());
                limits.signals.insert(signal.name(), off);
            }
        }
        let limited =
            limits.replay.is_some() || limits.metrics.is_some() || !limits.signals.is_empty();
        Self {
            settings,
            captures: vec![],
            limits: limited.then_some(limits),
        }
    }
}

fn check_rate(name: &str, rate: Option<f64>) -> Check {
    match rate {
        Some(rate) if !(0.0..=1.).contains(&rate) => Err(format!("{name} must be between 0 and 1")),
        _ => Ok(()),
    }
}

fn check_choice(name: &str, choice: Option<&String>, allowed: &[&str], listed: &str) -> Check {
    match choice {
        Some(choice) if !allowed.contains(&choice.as_str()) => {
            Err(format!("{name} must be {listed}"))
        }
        _ => Ok(()),
    }
}

fn check_mode(name: &str, mode: Option<&String>) -> Check {
    let allowed = ["off", "buffer", "stream"];
    check_choice(name, mode, &allowed, "off, buffer or stream")
}

/// Whether a trigger or capture may last this many seconds.
fn lasting(seconds: Option<f64>) -> bool {
    seconds.is_some_and(|seconds| seconds > 0. && seconds <= DAY)
}

impl SignalSettings {
    fn check(&self) -> Check {
        check_mode("mode", self.mode.as_ref())?;
        check_rate("sampleRate", self.sample_rate)?;
        check_choice(
            "minSeverity",
            self.min_severity.as_ref(),
            &["trace", "debug", "info", "warn", "error", "fatal"],
            "one of trace, debug, info, warn, error, fatal",
        )
    }
}

impl Replay {
    fn check(&self) -> Check {
        check_mode("replay.mode", self.mode.as_ref())?;
        check_rate("replay.sessionSampleRate", self.session_sample_rate)?;
        check_choice(
            "replay.captureMode",
            self.capture_mode.as_ref(),
            &["video", "wireframe"],
            "video or wireframe",
        )?;
        check_choice(
            "replay.images",
            self.images.as_ref(),
            &["off", "wifi", "always"],
            "off, wifi or always",
        )
    }
}

impl Metrics {
    fn check(&self) -> Check {
        if self
            .sample_rate
            .is_some_and(|rate| rate != 0. && !(0.001..=1.).contains(&rate))
        {
            return Err("metrics.sampleRate must be 0 or between 0.001 and 1".into());
        }
        if self
            .flush_seconds
            .is_some_and(|seconds| !(30..=3600).contains(&seconds))
        {
            return Err("metrics.flushSeconds must be between 30 and 3600".into());
        }
        Ok(())
    }
}

impl Buffer {
    fn check(&self) -> Check {
        for (name, value, most) in [
            ("maxBytes", self.max_bytes, 64 << 20),
            ("replayMaxBytes", self.replay_max_bytes, 64 << 20),
            ("maxAgeSeconds", self.max_age_seconds, 86400),
        ] {
            if value.is_some_and(|value| !(1..=most).contains(&value)) {
                return Err(format!("buffer.{name} must be between 1 and {most}"));
            }
        }
        Ok(())
    }
}

impl Trigger {
    fn check(&self) -> Check {
        if !is_trigger_id(&self.id) {
            return Err("id must be 1-64 letters, digits, '.', '_' or '-'".into());
        }
        check_rate("sampleRate", self.sample_rate)?;
        if self
            .cooldown_seconds
            .is_some_and(|seconds| !(0.0..=DAY).contains(&seconds))
        {
            return Err("cooldownSeconds must be between 0 and 86400".into());
        }
        if self.max_per_session.is_some_and(|most| most < 0) {
            return Err("maxPerSession must not be negative".into());
        }
        check_steps(&self.steps)?;
        if self.actions.len() > 5 {
            return Err("at most 5 actions".into());
        }
        if self.steps.is_empty() != self.actions.is_empty() {
            return Err(
                "steps and actions are given together, or neither to patch an existing trigger"
                    .into(),
            );
        }
        for (i, action) in self.actions.iter().enumerate() {
            action.check().map_err(|e| format!("actions[{i}]: {e}"))?;
        }
        Ok(())
    }
}

pub fn is_trigger_id(id: &str) -> bool {
    let allowed = |b: u8| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-');
    (1..=64).contains(&id.len()) && id.bytes().all(allowed)
}

pub fn check_steps(steps: &[Step]) -> Check {
    if steps.len() > 5 {
        return Err("at most 5 steps".into());
    }
    for (i, step) in steps.iter().enumerate() {
        step.check().map_err(|e| format!("steps[{i}].{e}"))?;
    }
    Ok(())
}

impl Step {
    fn check(&self) -> Check {
        let matcher = self.matcher.as_ref().ok_or("match is required")?;
        matcher.check().map_err(|e| format!("match: {e}"))?;
        if self.within_seconds.is_some() && !lasting(self.within_seconds) {
            return Err("withinSeconds must be between 1 and 86400".into());
        }
        if self.count.is_some_and(|count| !(1..=1000).contains(&count)) {
            return Err("count must be between 1 and 1000".into());
        }
        if self.period_seconds.is_some() && (self.count.is_none() || !lasting(self.period_seconds))
        {
            return Err("periodSeconds needs a count and must be between 1 and 86400".into());
        }
        Ok(())
    }
}

impl Action {
    fn check(&self) -> Check {
        let named = |name: &String| name == "*" || Signal::ALL.iter().any(|s| s.name() == name);
        if !self.signals.iter().flatten().all(named) {
            let names = Signal::ALL.map(Signal::name).join(", ");
            return Err(format!("signals may name {names} or *"));
        }
        let refused = match self.kind.as_str() {
            "flush" if !lasting(self.lookback_seconds) => {
                "flush needs lookbackSeconds between 1 and 86400"
            }
            kind @ ("stream" | "startReplay" | "capture") if !lasting(self.duration_seconds) => {
                return Err(format!("{kind} needs durationSeconds between 1 and 86400"));
            }
            "capture" if self.lookback_seconds.is_some() && !lasting(self.lookback_seconds) => {
                "capture lookbackSeconds must be between 1 and 86400"
            }
            "emit" if !(1..=128).contains(&self.event_name.len()) => {
                "emit needs an eventName of at most 128 characters"
            }
            "flush" | "stream" | "startReplay" | "capture" | "emit" => return Ok(()),
            _ => "type must be flush, stream, startReplay, capture or emit",
        };
        Err(refused.into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(document: Value) -> Check<String> {
        Settings::parse(Some(document)).map_err(|e| e.message().to_string())
    }

    #[test]
    fn a_document_has_one_spelling() {
        let document = json!({
            "triggers": [{"actions": [{"attributes": {"b": "2", "a": "<1>"}, "eventName": "e",
                "signals": [], "type": "emit"}],
                "steps": [{"count": 2, "match": {"value": 5.0, "op": "eq", "key": "k"}}], "id": "t"}],
            "sessions": null,
            "signals": {"custom": {"sampleRate": 1.0}, "errors": {"mode": "off"}},
        });
        assert_eq!(
            parse(document).unwrap(),
            r#"{"schemaVersion":1,"signals":{"errors":{"mode":"off"},"custom":{"sampleRate":1}},"triggers":[{"id":"t","steps":[{"match":{"key":"k","op":"eq","value":5},"count":2}],"actions":[{"type":"emit","signals":[],"eventName":"e","attributes":{"a":"\u003c1\u003e","b":"2"}}]}]}"#
        );
        assert_eq!(Settings::parse(None).unwrap(), r#"{"schemaVersion":1}"#);
    }

    #[test]
    fn signals_go_by_their_names() {
        for signal in Signal::ALL {
            assert_eq!(json!(signal), signal.name());
        }
        assert!(parse(json!({"signals": {"zzz": {}}})).is_err());
    }

    #[test]
    fn a_plan_switches_off_what_it_would_drop() {
        let none = Permission {
            exceptions: true,
            data: false,
            replay: false,
        };
        let text = canonical(&ClientSettings::new(Settings::default(), none)).unwrap();
        let document: Value = serde_json::from_str(&text).unwrap();
        assert_eq!(document["signals"]["errors"], Value::Null);
        assert_eq!(document["signals"]["network"], json!({"mode": "off"}));
        assert_eq!(document["metrics"], json!({"enabled": false}));
        assert_eq!(document["limits"]["replay"], "off");
        let limited: Vec<_> = document["limits"]["signals"]
            .as_object()
            .unwrap()
            .keys()
            .collect();
        assert!(limited.is_sorted() && limited.len() == 9, "{limited:?}");
    }

    #[test]
    fn a_later_rule_goes_over_an_earlier_one() {
        let mut settings = json!({"schemaVersion": 1});
        for rule in [
            json!({"signals": {"errors": {"mode": "off", "sampleRate": 1}},
                "triggers": [{"id": "a", "steps": [1, 2], "actions": [1]}]}),
            json!({"signals": {"errors": {"mode": "stream"}},
                "triggers": [{"id": "a", "enabled": false}, {"id": "b", "steps": [3]}]}),
            json!({"triggers": [{"id": "b", "steps": [4]}]}),
        ] {
            overlay(&mut settings, rule);
        }
        assert_eq!(
            settings,
            json!({"schemaVersion": 1,
                "signals": {"errors": {"mode": "stream", "sampleRate": 1}},
                "triggers": [{"id": "a", "steps": [1, 2], "actions": [1], "enabled": false},
                    {"id": "b", "steps": [4]}]})
        );
    }
}
