use super::*;
use opentelemetry_proto::tonic::trace::v1::Span;
type Fields = BTreeMap<String, String>;
pub fn is_model(span: &Span) -> bool {
    for kv in &span.attributes {
        if kv.key == "openinference.span.kind"
            && let Some(v) = kv.value.as_ref()
        {
            let kind = crate::ingest::text(v);
            if !kind.is_empty() {
                return kind == "LLM";
            }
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
        let (languages, terms) = app.db()?.query_row(
            "SELECT ai_flagged_languages,ai_flagged_terms FROM projects WHERE id=?",
            [p],
            |r| Ok((r.get::<_, Value>(0)?, r.get::<_, Value>(1)?)),
        )?;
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
            let tokens = words(&value[..value.floor_char_boundary(value.len().min(256 * 1024))]);
            for (i, key) in tokens.iter().enumerate() {
                if let Some(phrases) = self.0.get(key) {
                    for phrase in phrases {
                        if phrase.split(' ').zip(&tokens[i..]).all(|(a, b)| a == b)
                            && phrase.split(' ').count() <= tokens.len() - i
                        {
                            found.insert(phrase.as_str());
                            if found.len() == 20 {
                                break;
                            }
                        }
                    }
                }
                if found.len() >= 20 {
                    break;
                }
            }
        }
        found.into_iter().take(20).collect::<Vec<_>>().join(",")
    }
}
fn tools(output: &str, fields: &Fields) -> (i64, String) {
    let mut count = 0;
    let mut names = vec![];
    let mut add = |value: &str| {
        let name = value.trim().replace(',', " ");
        if !name.is_empty() {
            count += 1;
            if !names.contains(&name) {
                names.push(name)
            }
        }
    };
    if let Ok(v) = serde_json::from_str::<Value>(output) {
        for choice in array(&v["choices"]) {
            for tool in array(&choice["message"]["tool_calls"]) {
                add(text(&tool["function"], "name"));
            }
        }
        for part in array(&v["content"]) {
            if part["type"] == "tool_use" {
                add(text(part, "name"))
            }
        }
        for msg in array(&v) {
            for part in array(&msg["parts"]) {
                if matches!(text(part, "type"), "tool_use" | "tool_call") {
                    add(text(part, "name"))
                }
            }
        }
    }
    if count == 0
        && fields
            .get("gen_ai.operation.name")
            .is_some_and(|n| n == "execute_tool")
        && let Some(name) = fields.get("gen_ai.tool.name")
    {
        let name = name.trim().replace(',', " ");
        if !name.is_empty() {
            names.push(name);
            count = 1;
        }
    }
    (count, names.join(","))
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
    pub resource: &'a Fields,
    pub matcher: &'a Matcher,
}
impl CallData<'_> {
    pub fn store(&self, db: &telemetry::Connection, s: &Span, mut fields: Fields) -> Result {
        for kv in &s.attributes {
            if matches!(
                kv.key.as_str(),
                "gen_ai.input.messages"
                    | "gen_ai.output.messages"
                    | "gen_ai.response.finish_reasons"
            ) && let Some(v) = &kv.value
            {
                fields.insert(kv.key.clone(), crate::ingest::text(v));
            }
        }
        let value = |keys: &[&str]| {
            keys.iter()
                .filter_map(|k| fields.get(*k))
                .find(|x| !x.is_empty())
                .map_or("", String::as_str)
        };
        let resource = |k: &str| self.resource.get(k).map_or("", String::as_str);
        let input = value(&[
            "gen_ai.prompt",
            "gen_ai.input.messages",
            "trace.input",
            "span.input",
            "input.value",
        ]);
        let output = value(&[
            "gen_ai.completion",
            "gen_ai.output.messages",
            "trace.output",
            "span.output",
            "output.value",
        ]);
        let key = format!("ai-traces/{}/{}.json", self.project, self.uuid);
        if !input.is_empty() || !output.is_empty() {
            let file = root().join(&key);
            std::fs::create_dir_all(file.parent().unwrap()).map_err(internal)?;
            let temp = file.with_extension(Uuid::new_v4().to_string());
            std::fs::write(&temp, json!({"input":input,"output":output}).to_string())
                .map_err(internal)?;
            std::fs::rename(temp, file).map_err(internal)?;
        }
        let (tool_count, names) = tools(output, &fields);
        let terms = self.matcher.scan(input, output);
        let int = |keys: &[&str]| value(keys).parse::<i64>().ok();
        let cost = |keys: &[&str]| value(keys).parse::<f64>().ok().filter(|n| n.is_finite());
        let a = int(&[
            "gen_ai.usage.input_tokens",
            "gen_ai.usage.prompt_tokens",
            "llm.token_count.prompt",
        ])
        .unwrap_or(0);
        let b = int(&[
            "gen_ai.usage.output_tokens",
            "gen_ai.usage.completion_tokens",
            "llm.token_count.completion",
        ])
        .unwrap_or(0);
        let total = int(&["gen_ai.usage.total_tokens", "llm.token_count.total"])
            .unwrap_or(a.saturating_add(b));
        let cached = int(&[
            "gen_ai.usage.cache_read.input_tokens",
            "gen_ai.usage.input_tokens.cached",
            "llm.token_count.prompt_details.cache_read",
            "llm.token_count.prompt_details.cache_input",
        ])
        .unwrap_or(0);
        let reasoning = int(&[
            "gen_ai.usage.reasoning.output_tokens",
            "gen_ai.usage.output_tokens.reasoning",
            "gen_ai.usage.reasoning_tokens",
            "llm.token_count.completion_details.reasoning",
        ])
        .unwrap_or(0);
        let input_cost = cost(&["gen_ai.usage.input_cost", "llm.cost.prompt"]).unwrap_or_default();
        let output_cost =
            cost(&["gen_ai.usage.output_cost", "llm.cost.completion"]).unwrap_or_default();
        let sum = cost(&["gen_ai.usage.total_cost", "llm.cost.total"])
            .unwrap_or(input_cost + output_cost);
        let name = match value(&["trace.name"]) {
            "" => s.name.as_str(),
            v => v,
        };
        let conversation = [
            value(&["gen_ai.conversation.id", "session.id"]),
            resource("session.id"),
            self.trace,
        ]
        .into_iter()
        .find(|x| !x.is_empty())
        .unwrap_or_default();
        let custom = fields
            .iter()
            .filter(|(k, _)| {
                ![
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
                    "gen_ai.conversation.id",
                    "gen_ai.tool.",
                    "trace.name",
                    "trace.input",
                    "trace.output",
                    "span.input",
                    "span.output",
                    "user.id",
                    "llm.input_messages.",
                    "llm.output_messages.",
                    "input.value",
                    "output.value",
                ]
                .iter()
                .any(|prefix| k.starts_with(prefix))
            })
            .collect::<BTreeMap<_, _>>();
        db.execute("INSERT INTO ai_traces_v2(id,project_id,trace_id,span_id,parent_span_id,recorded_at,duration,status_code,model,response_model,provider,operation,input_tokens,output_tokens,total_tokens,cached_tokens,reasoning_tokens,input_cost,output_cost,total_cost,trace_name,user_id,finish_reason,server_name,app_version,storage_key,attributes,is_root,conversation_id,tool_call_count,tool_names,flagged,flagged_terms) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",telemetry::params![
 self.uuid,self.project,self.trace,self.span,self.parent,self.at,self.duration,self.status,value(&["gen_ai.request.model","llm.request.model_name","llm.model_name"]),value(&["gen_ai.response.model","llm.response.model_name"]),value(&["gen_ai.system","gen_ai.provider.name","llm.provider","llm.system"]),value(&["gen_ai.operation.name"]),a,b,total,cached,reasoning,input_cost,output_cost,sum,name,value(&["user.id"]),value(&["gen_ai.response.finish_reason","gen_ai.response.finish_reasons","llm.finish_reason"]),resource("service.name"),resource("service.version"),key,json!(custom),self.parent.is_empty(),conversation,tool_count,names,!terms.is_empty(),terms])?;
        Ok(
            json!({"cost":sum,"name":name,"conversation":conversation,"terms":terms,"user":value(&["user.id"])}),
        )
    }
}
