use super::*;
use crate::ingest::string_attr;
use opentelemetry_proto::tonic::{
    common::v1::{AnyValue, KeyValue, any_value::Value as Field},
    trace::v1::Span,
};
type Fields = BTreeMap<String, String>;
fn string(v: Option<&AnyValue>) -> &str {
    match v.and_then(|v| v.value.as_ref()) {
        Some(Field::StringValue(s)) => s,
        _ => "",
    }
}
pub fn is_model(span: &Span) -> bool {
    for kv in &span.attributes {
        let kind = string(kv.value.as_ref());
        if kv.key == "openinference.span.kind" && !kind.is_empty() {
            return kind == "LLM";
        }
    }
    span.attributes.iter().any(|a| a.key.starts_with("gen_ai."))
}
fn words(s: &str) -> Vec<String> {
    s.split(|c: char| !c.is_alphanumeric())
        .filter(|s| !s.is_empty())
        .map(str::to_lowercase)
        .collect()
}
pub struct Matcher(BTreeMap<String, Vec<String>>);
impl Matcher {
    pub fn load(app: &App, p: &str) -> Result<Self> {
        let (mut languages, terms) = app.known.languages.or_last(p, || {
            Ok(app.read()?.query_row(
                "SELECT ai_flagged_languages,ai_flagged_terms FROM projects WHERE id=?",
                [p],
                |r| {
                    Ok((
                        r.get::<_, crate::go_json::Column>(0).map(|c| c.0)?,
                        r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?,
                    ))
                },
            )?)
        })?;
        if languages.is_null() {
            languages = json!(["en"]);
        }
        let mut list = terms
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .collect::<Vec<_>>();
        macro_rules! packs{($($lang:literal),*)=>{$(if languages.as_array().is_some_and(|xs|xs.iter().any(|v|v==$lang)){
 list.extend(include_str!(concat!("../../../backend/app/services/contentflag/terms/",$lang,".txt")).lines().map(str::trim).filter(|s|!s.starts_with('#')));
 })*}}
        packs!("en", "de", "fr", "es", "it", "pt", "sr");
        let mut index = BTreeMap::<String, Vec<String>>::new();
        for term in list {
            let tokens = words(term);
            if let Some(first) = tokens.first() {
                index
                    .entry(first.clone())
                    .or_default()
                    .push(tokens.join(" "));
            }
        }
        Ok(Self(index))
    }
    fn scan(&self, input: &str, output: &str) -> String {
        let mut found = BTreeSet::new();
        for value in [input, output] {
            if found.len() >= 20 {
                break;
            }
            let tokens = words(&value[..value.floor_char_boundary(value.len().min(256 * 1024))]);
            for (i, key) in tokens.iter().enumerate() {
                if found.len() >= 20 {
                    break;
                }
                if let Some(phrases) = self.0.get(key) {
                    for phrase in phrases {
                        if phrase.split(' ').zip(&tokens[i..]).all(|(a, b)| a == b)
                            && phrase.split(' ').count() <= tokens.len() - i
                        {
                            found.insert(phrase.as_str());
                        }
                    }
                }
            }
        }
        found.into_iter().take(20).collect::<Vec<_>>().join(",")
    }
}
const MAX_TOOL_NAMES: usize = 50;
fn tool_calls(output: &str, attrs: &Attributes) -> (i64, String) {
    #[derive(Deserialize)]
    struct Named {
        name: Option<String>,
    }
    #[derive(Deserialize)]
    struct Call {
        function: Option<Named>,
    }
    #[derive(Deserialize)]
    struct Message {
        tool_calls: Option<Vec<Call>>,
    }
    #[derive(Deserialize)]
    struct Choice {
        message: Option<Message>,
    }
    #[derive(Deserialize)]
    struct Part {
        #[serde(rename = "type")]
        kind: Option<String>,
        name: Option<String>,
    }
    #[derive(Deserialize)]
    struct Object {
        choices: Option<Vec<Choice>>,
        content: Option<Vec<Part>>,
    }
    #[derive(Deserialize)]
    struct Parts {
        parts: Option<Vec<Part>>,
    }
    let mut count = 0;
    let mut names: Vec<String> = vec![];
    let mut record = |name: Option<String>| {
        count += 1;
        let name = sanitize(&name.unwrap_or_default());
        if !name.is_empty() && names.len() < MAX_TOOL_NAMES && !names.contains(&name) {
            names.push(name)
        }
    };
    if !output.is_empty() {
        if let Ok(v) = crate::go_json::from_str::<Option<Object>>(output) {
            let v = v.unwrap_or(Object {
                choices: None,
                content: None,
            });
            for choice in v.choices.into_iter().flatten() {
                for call in choice
                    .message
                    .and_then(|m| m.tool_calls)
                    .into_iter()
                    .flatten()
                {
                    record(call.function.and_then(|f| f.name));
                }
            }
            for part in v.content.into_iter().flatten() {
                if part.kind.as_deref() == Some("tool_use") {
                    record(part.name);
                }
            }
        } else if let Ok(messages) = crate::go_json::from_str::<Option<Vec<Option<Parts>>>>(output)
        {
            for message in messages.into_iter().flatten().flatten() {
                for part in message.parts.into_iter().flatten() {
                    if matches!(part.kind.as_deref(), Some("tool_call" | "tool_use")) {
                        record(part.name);
                    }
                }
            }
        }
    }
    if count == 0 && attrs.text(&["gen_ai.operation.name"]) == "execute_tool" {
        count = 1;
        let name = sanitize(attrs.text(&["gen_ai.tool.name"]));
        if !name.is_empty() {
            names = vec![name];
        }
    }
    (count, names.join(","))
}
fn sanitize(name: &str) -> String {
    name.replace(',', "").trim().to_owned()
}
struct Attributes<'a>(HashMap<&'a str, &'a AnyValue>);
impl<'a> Attributes<'a> {
    fn new(kvs: &'a [KeyValue]) -> Self {
        Self(
            kvs.iter()
                .filter_map(|kv| Some((kv.key.as_str(), kv.value.as_ref()?)))
                .collect(),
        )
    }
    fn text(&self, keys: &[&str]) -> &'a str {
        keys.iter()
            .map(|k| string(self.0.get(k).copied()))
            .find(|s| !s.is_empty())
            .unwrap_or_default()
    }
    fn integer(&self, keys: &[&str]) -> Option<i64> {
        keys.iter()
            .find_map(|k| match self.0.get(k)?.value.as_ref()? {
                Field::IntValue(n) => Some(*n),
                _ => None,
            })
    }
    fn cost(&self, keys: &[&str]) -> Option<f64> {
        keys.iter()
            .find_map(|k| match self.0.get(k)?.value.as_ref()? {
                Field::DoubleValue(n) => Some(*n),
                Field::IntValue(n) => Some(*n as f64),
                _ => None,
            })
    }
    fn side(&self, side: &str, legacy: &str) -> String {
        let s = self.text(&[legacy]);
        if !s.is_empty() {
            return s.to_owned();
        }
        if let Some(v) = self.0.get(format!("gen_ai.{side}.messages").as_str()) {
            let s = crate::ingest::text(v);
            if !s.is_empty() {
                return s;
            }
        }
        let s = self.text(&[&format!("trace.{side}"), &format!("span.{side}")]);
        if !s.is_empty() {
            return s.to_owned();
        }
        if self.text(&["openinference.span.kind"]) == "LLM" {
            let s = self.messages(&format!("llm.{side}_messages."));
            if !s.is_empty() {
                return s;
            }
            return self.text(&[&format!("{side}.value")]).to_owned();
        }
        String::new()
    }
    // OpenInference flattens messages into llm.input_messages.<i>.message.* attributes.
    fn messages(&self, prefix: &str) -> String {
        #[derive(Default)]
        struct Message<'a> {
            role: &'a str,
            content: &'a str,
            tool_call_id: &'a str,
            contents: BTreeMap<i64, Vec<(&'static str, Value)>>,
            calls: BTreeMap<i64, BTreeMap<&'static str, &'a str>>,
        }
        fn indexed(field: &str) -> Option<(i64, &str)> {
            let (index, tail) = field.split_once('.')?;
            let n: i64 = index.parse().ok().filter(|n| *n >= 0)?;
            (!index.starts_with('+')).then_some((n, tail))
        }
        let mut indexed_messages: BTreeMap<i64, Message> = BTreeMap::new();
        for (key, v) in &self.0 {
            let Some(tail) = key.strip_prefix(prefix) else {
                continue;
            };
            let Some((n, tail)) = indexed(tail) else {
                continue;
            };
            let Some(field) = tail.strip_prefix("message.") else {
                continue;
            };
            let m = indexed_messages.entry(n).or_default();
            let value = string(Some(v));
            match field {
                "role" => m.role = value,
                "content" => m.content = value,
                "tool_call_id" => m.tool_call_id = value,
                _ => {
                    let (group, tail) = field.split_once('.').unwrap_or((field, ""));
                    let Some((i, key)) = indexed(tail) else {
                        continue;
                    };
                    match group {
                        "tool_calls" => {
                            let slot = match key {
                                "tool_call.function.name" => "name",
                                "tool_call.function.arguments" => "arguments",
                                "tool_call.id" => "id",
                                _ => continue,
                            };
                            m.calls.entry(i).or_default().insert(slot, value);
                        }
                        "contents" => {
                            let part = match key {
                                "message_content.text" => {
                                    part(&[("type", "text"), ("content", value)])
                                }
                                "message_content.image.image.url" => {
                                    part(&[("type", "uri"), ("uri", value), ("modality", "image")])
                                }
                                _ => continue,
                            };
                            m.contents.insert(i, part);
                        }
                        _ => {}
                    }
                }
            }
        }
        type Part = Vec<(&'static str, Value)>;
        fn part(fields: &[(&'static str, &str)]) -> Part {
            fields
                .iter()
                .filter(|(k, v)| *k == "type" || !v.is_empty())
                .map(|(k, v)| (*k, json!(v)))
                .collect()
        }
        fn encode(part: &Part) -> String {
            const ORDER: [&str; 8] = [
                "type",
                "content",
                "uri",
                "modality",
                "id",
                "name",
                "arguments",
                "response",
            ];
            let fields: Vec<String> = ORDER
                .iter()
                .filter_map(|k| {
                    let (_, v) = part.iter().find(|(key, _)| key == k)?;
                    Some(format!("{}:{}", json!(k), go_json_value(v)))
                })
                .collect();
            format!("{{{}}}", fields.join(","))
        }
        let mut messages = vec![];
        for m in indexed_messages.into_values() {
            let mut parts: Vec<Part> = vec![];
            if !m.content.is_empty() && m.contents.is_empty() {
                parts.push(part(&[("type", "text"), ("content", m.content)]));
            }
            parts.extend(m.contents.values().cloned());
            if m.role == "tool" && !m.tool_call_id.is_empty() {
                let response = if m.contents.is_empty() {
                    json!(m.content)
                } else if parts.len() == 1
                    && parts[0].iter().any(|(k, v)| *k == "type" && v == "text")
                {
                    parts[0]
                        .iter()
                        .find(|(k, _)| *k == "content")
                        .map_or(json!(""), |(_, v)| v.clone())
                } else {
                    Value::Array(
                        parts
                            .iter()
                            .map(|p| crate::go_json::from_str(&encode(p)).unwrap_or_default())
                            .collect(),
                    )
                };
                let mut call = part(&[("type", "tool_call_response"), ("id", m.tool_call_id)]);
                call.push(("response", response));
                parts = vec![call];
            }
            for call in m.calls.values() {
                let get = |k| call.get(k).copied().unwrap_or_default();
                parts.push(part(&[
                    ("type", "tool_call"),
                    ("id", get("id")),
                    ("name", get("name")),
                    ("arguments", get("arguments")),
                ]));
            }
            if !parts.is_empty() && !m.role.is_empty() {
                messages.push(format!(
                    "{{\"role\":{},\"parts\":[{}]}}",
                    go_json_value(&json!(m.role)),
                    parts.iter().map(encode).collect::<Vec<_>>().join(",")
                ));
            }
        }
        if messages.is_empty() {
            return String::new();
        }
        format!("[{}]", messages.join(","))
    }
}
// encoding/json escapes HTML characters; the field order above is the struct order Go writes.
fn go_json_value(v: &Value) -> String {
    serde_json::to_string(v)
        .unwrap_or_default()
        .replace('<', "\\u003c")
        .replace('>', "\\u003e")
        .replace('&', "\\u0026")
        .replace('\u{2028}', "\\u2028")
        .replace('\u{2029}', "\\u2029")
}
pub struct CallData<'a> {
    pub project: &'a str,
    pub uuid: &'a str,
    pub trace: &'a str,
    pub span: &'a str,
    pub parent: &'a str,
    pub at: &'a str,
    pub duration: i64,
    pub status: i32,
    pub resource: &'a [KeyValue],
    pub service: &'a str,
    pub version: &'a str,
    pub matcher: &'a Matcher,
}
const STANDARD: &[&str] = &[
    "gen_ai.request.model",
    "gen_ai.response.model",
    "gen_ai.system",
    "gen_ai.provider.name",
    "gen_ai.operation.name",
    "gen_ai.usage.",
    "gen_ai.prompt",
    "gen_ai.completion",
    "gen_ai.input.messages",
    "gen_ai.output.messages",
    "gen_ai.response.finish_reason",
    "gen_ai.response.finish_reasons",
    "gen_ai.conversation.id",
    "gen_ai.tool.",
    "trace.name",
    "trace.input",
    "trace.output",
    "span.input",
    "span.output",
    "user.id",
];
/// The prompt and completion of a call and the object they go to.
pub type Payload = (String, String);
/// Go's upload goroutine: the rows are stored already, so a slow or failing store costs nobody else.
pub fn upload(payloads: Vec<Payload>) {
    if payloads.is_empty() {
        return;
    }
    std::thread::spawn(move || {
        for (key, content) in payloads {
            if let Err(e) = storage::write(&key, content.as_bytes()) {
                monitoring::capture(format!(
                    "failed to write AI trace conversation (key={key}): {e:#}"
                ))
            }
        }
    });
}
impl CallData<'_> {
    pub fn store(
        &self,
        db: &telemetry::Connection,
        s: &Span,
        fields: &Fields,
        payloads: &mut Vec<Payload>,
    ) -> Result {
        let a = Attributes::new(&s.attributes);
        let input = a.side("input", "gen_ai.prompt");
        let output = a.side("output", "gen_ai.completion");
        let key = format!("ai-traces/{}/{}.json", self.project, self.uuid);
        if !input.is_empty() || !output.is_empty() {
            payloads.push((
                key.clone(),
                json!({"input":input,"output":output}).to_string(),
            ));
        }
        let (tool_count, names) = tool_calls(&output, &a);
        let terms = self.matcher.scan(&input, &output);
        let prompt = a
            .integer(&[
                "gen_ai.usage.input_tokens",
                "gen_ai.usage.prompt_tokens",
                "llm.token_count.prompt",
            ])
            .unwrap_or(0);
        let completion = a
            .integer(&[
                "gen_ai.usage.output_tokens",
                "gen_ai.usage.completion_tokens",
                "llm.token_count.completion",
            ])
            .unwrap_or(0);
        let total = a
            .integer(&["gen_ai.usage.total_tokens", "llm.token_count.total"])
            .unwrap_or(prompt.wrapping_add(completion));
        let cached = a
            .integer(&[
                "gen_ai.usage.cache_read.input_tokens",
                "gen_ai.usage.input_tokens.cached",
                "llm.token_count.prompt_details.cache_read",
                "llm.token_count.prompt_details.cache_input",
            ])
            .unwrap_or(0);
        let reasoning = a
            .integer(&[
                "gen_ai.usage.reasoning.output_tokens",
                "gen_ai.usage.output_tokens.reasoning",
                "gen_ai.usage.reasoning_tokens",
                "llm.token_count.completion_details.reasoning",
            ])
            .unwrap_or(0);
        let input_cost = a
            .cost(&["gen_ai.usage.input_cost", "llm.cost.prompt"])
            .unwrap_or_default();
        let output_cost = a
            .cost(&["gen_ai.usage.output_cost", "llm.cost.completion"])
            .unwrap_or_default();
        let sum = a
            .cost(&["gen_ai.usage.total_cost", "llm.cost.total"])
            .unwrap_or(input_cost + output_cost);
        let name = match a.text(&["trace.name"]) {
            "" => s.name.as_str(),
            v => v,
        };
        let mut finish = a.text(&["gen_ai.response.finish_reason"]).to_owned();
        if finish.is_empty() {
            finish = s
                .attributes
                .iter()
                .filter(|kv| kv.key == "gen_ai.response.finish_reasons")
                .filter_map(|kv| kv.value.as_ref()?.value.as_ref())
                .flat_map(|v| match v {
                    Field::StringValue(s) => vec![s.as_str()],
                    Field::ArrayValue(items) => {
                        items.values.iter().map(|i| string(Some(i))).collect()
                    }
                    _ => vec![],
                })
                .filter(|s| !s.is_empty())
                .collect::<Vec<_>>()
                .join(",");
        }
        if finish.is_empty() {
            finish = a.text(&["llm.finish_reason"]).to_owned();
        }
        let conversation = [
            string_attr(&s.attributes, "gen_ai.conversation.id"),
            string_attr(&s.attributes, "session.id"),
            string_attr(self.resource, "session.id"),
        ]
        .into_iter()
        .find(|x| !x.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(|| {
            Uuid::parse_str(self.trace).map_or(self.trace.to_owned(), |id| id.to_string())
        });
        let user = a.text(&["user.id"]);
        let openinference = fields
            .get("openinference.span.kind")
            .is_some_and(|k| k == "LLM");
        let custom = fields
            .iter()
            .filter(|(k, _)| {
                !(openinference
                    && (matches!(k.as_str(), "input.value" | "output.value")
                        || k.starts_with("llm.input_messages.")
                        || k.starts_with("llm.output_messages.")))
                    && !STANDARD.iter().any(|prefix| k.starts_with(prefix))
            })
            .collect::<BTreeMap<_, _>>();
        db.execute("INSERT INTO ai_traces_v2(id,project_id,trace_id,span_id,parent_span_id,recorded_at,duration,status_code,model,response_model,provider,operation,input_tokens,output_tokens,total_tokens,cached_tokens,reasoning_tokens,input_cost,output_cost,total_cost,trace_name,user_id,finish_reason,server_name,app_version,storage_key,attributes,is_root,conversation_id,tool_call_count,tool_names,flagged,flagged_terms) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",telemetry::params![
 self.uuid,self.project,self.trace,self.span,self.parent,self.at,self.duration,self.status as u8,a.text(&["gen_ai.request.model","llm.request.model_name","llm.model_name"]),a.text(&["gen_ai.response.model","llm.response.model_name"]),a.text(&["gen_ai.system","gen_ai.provider.name","llm.provider","llm.system"]),a.text(&["gen_ai.operation.name"]),prompt,completion,total,cached,reasoning,input_cost,output_cost,sum,name,user,finish,self.service,self.version,key,json!(custom),self.parent.is_empty(),conversation,tool_count,names,!terms.is_empty(),terms])?;
        Ok(json!({"cost":sum,"name":name,"conversation":conversation,"terms":terms,"user":user}))
    }
}
