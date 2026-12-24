//! The MCP server behind `traceway mcp` and the `/mcp` endpoints of a Traceway instance. It
//! answers from texts embedded in the binary, and its tools call the instance's API.
mod catalog;
pub mod message;
mod schema;
pub(super) mod stdio;
mod tools;

use crate::{
    VERSION,
    api::{Api, Body, Instance, Method, Query},
    commands::sre,
    edition::Edition,
    error::{Failure, Hint, Kind, Result, usage},
    plan::field,
};
use message::{Error, Message, Outcome, Payload, Reply, params, result};
use serde::Deserialize;
use serde_json::{Value, json};
use std::borrow::Cow;

/// The revisions of MCP this server speaks, newest first.
pub const VERSIONS: [&str; 4] = ["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"];

/// An instance, asked with a token that nothing renews.
struct Bearer {
    instance: Instance,
    token: String,
}

impl Api for Bearer {
    fn send(&mut self, method: Method, path: &str, query: Query, body: Body) -> Result {
        self.instance.send(&self.token, method, path, query, &body)
    }
}

pub struct Server {
    api: Box<dyn Api + Send>,
    /// The address of the instance as its users know it.
    base: String,
    /// The project of the calls that name none, or nothing.
    project: String,
    edition: Edition,
    /// What to do about a token that the instance no longer takes.
    auth_hint: String,
    /// The version of this program, as `initialize` reports it.
    version: &'static str,
    /// The revision agreed on in `initialize`, none before it.
    protocol: Option<&'static str>,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Initialize {
    protocol_version: String,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct List {
    cursor: Option<String>,
}

#[derive(Deserialize)]
struct Named {
    name: String,
    arguments: Option<Value>,
}

#[derive(Deserialize)]
struct Resource {
    uri: String,
}

impl Server {
    pub fn bearer(
        endpoint: String,
        base: String,
        token: String,
        project: String,
        write: bool,
    ) -> reqwest::Result<Self> {
        let instance = Instance::new(&endpoint)?;
        Ok(Self {
            api: Box::new(Bearer { instance, token }),
            base,
            project,
            edition: match write {
                true => Edition::Write,
                false => Edition::Read,
            },
            auth_hint: "the access token was rejected; re-authenticate this MCP connection from your client (OAuth clients refresh automatically; PAT setups need a new token)".into(),
            version: VERSION,
            protocol: None,
        })
    }

    /// The version to report instead of this crate's.
    pub fn reporting(self, version: &'static str) -> Self {
        Self { version, ..self }
    }

    /// Takes up a session that was initialized before.
    pub fn resumed(self) -> Self {
        Self {
            protocol: Some(VERSIONS[0]),
            ..self
        }
    }

    pub fn is_initialized(&self) -> bool {
        self.protocol.is_some()
    }

    /// Answers a request. Notifications and responses get no answer, and this server acts on none.
    pub fn answer(&mut self, message: &Message) -> Option<Reply> {
        let (id, method) = message.request()?;
        Some(Reply::new(id.clone(), self.outcome(method, message)))
    }

    /// Answers one line of the stdio transport.
    fn line(&mut self, line: &str) -> Option<String> {
        let payload = match Payload::read(line.as_bytes()) {
            Ok(payload) => payload,
            Err(e) => return Some(Reply::refusal(None, e).to_string()),
        };
        if matches!(payload, Payload::Batch(_))
            && self.protocol.is_some_and(|v| !message::has_batches(v))
        {
            let refusal = Error::new(
                Error::INVALID_REQUEST,
                "this revision of MCP has no batches",
            );
            return Some(Reply::refusal(None, refusal).to_string());
        }
        let mut replies: Vec<_> = payload
            .messages()
            .iter()
            .filter_map(|message| self.answer(message))
            .map(|reply| reply.to_string())
            .collect();
        match payload {
            Payload::One(_) => replies.pop(),
            Payload::Batch(_) if replies.is_empty() => None,
            Payload::Batch(_) => Some(format!("[{}]", replies.join(","))),
        }
    }

    fn outcome(&mut self, method: &str, message: &Message) -> Outcome {
        if let Some(version) = message.version()
            && !VERSIONS.contains(&version)
            && method != "server/discover"
        {
            return Err(Error::version(version));
        }
        if !self.is_initialized() && !matches!(method, "initialize" | "ping" | "server/discover") {
            return Err(Error::new(
                Error::INVALID_REQUEST,
                format!("{method:?} is invalid before the session is initialized"),
            ));
        }
        let texts = self.texts();
        match method {
            "initialize" => self.initialize(params(&message.params)?),
            "ping" | "logging/setLevel" => result(&json!({})),
            "tools/list"
            | "prompts/list"
            | "skills/list"
            | "resources/list"
            | "resources/templates/list" => {
                let List { cursor } = params(&message.params)?;
                if cursor.is_some_and(|cursor| !cursor.is_empty()) {
                    return Err(Error::params(format!(
                        "invalid cursor: {method} answers everything in one page"
                    )));
                }
                Ok(Cow::Borrowed(&texts.lists[method]))
            }
            "tools/call" => self.call(params(&message.params)?),
            "prompts/get" => prompt(texts, params(&message.params)?),
            "skills/get" => {
                let Resource { uri } = params(&message.params)?;
                let skill = texts.skills.get(&uri);
                let skill =
                    skill.ok_or_else(|| Error::params(format!("no skill is served at {uri:?}")))?;
                Ok(Cow::Borrowed(&skill.0))
            }
            "resources/read" => {
                let Resource { uri } = params(&message.params)?;
                let document = texts
                    .documents
                    .get(&uri)
                    .ok_or_else(|| Error::params("resource not found").with(json!({"uri": uri})))?;
                Ok(Cow::Borrowed(&document.0))
            }
            _ => Err(Error::method(method)),
        }
    }

    fn texts(&self) -> &'static catalog::Edition {
        catalog::edition(self.edition.can_write(), sre::is_cloud(&self.base))
    }

    fn initialize(&mut self, asked: Initialize) -> Outcome {
        if self.is_initialized() {
            return Err(Error::new(
                Error::INVALID_REQUEST,
                "the session is initialized already",
            ));
        }
        let protocol = VERSIONS
            .into_iter()
            .find(|version| *version == asked.protocol_version)
            .unwrap_or(VERSIONS[0]);
        self.protocol = Some(protocol);
        let mut hello = self.texts().initialize.clone();
        hello["protocolVersion"] = json!(protocol);
        hello["serverInfo"]["version"] = json!(self.version);
        let written_for = if sre::is_cloud(&self.base) {
            "https://cloud.tracewayapp.com"
        } else {
            "http://traceway.invalid"
        };
        hello["instructions"] =
            json!(field(&hello, "instructions").replace(written_for, &self.base));
        result(&hello)
    }

    /// Runs a tool. What goes wrong inside it is a result too, for the model to read.
    fn call(&mut self, call: Named) -> Outcome {
        let tools = &self.texts().tools;
        let tool = tools
            .iter()
            .find(|tool| tool.name == call.name)
            .ok_or_else(|| Error::params(format!("unknown tool {:?}", call.name)))?;
        let arguments = call.arguments.unwrap_or_else(|| json!({}));
        let answer = schema::check(&tool.input_schema, &arguments)
            .map_err(usage)
            .and_then(|()| self.tool(&call.name, &arguments));
        result(&match answer {
            Ok(answer) => json!({
                "content": [{"type": "text", "text": answer.to_string()}],
                "structuredContent": answer,
            }),
            Err(e) => json!({
                "content": [{"type": "text", "text": self.explain(&e)}],
                "isError": true,
            }),
        })
    }

    fn explain(&self, failure: &Failure) -> String {
        let Failure { kind, message, .. } = failure;
        match (kind, &failure.hint) {
            (Kind::Usage, _) => format!("error=invalid_argument: {message}"),
            (Kind::TokenExpired, _) => {
                format!("error={kind}: {message}. Hint: {}", self.auth_hint)
            }
            (Kind::ConnectionFailed, Hint::Say(hint)) => {
                format!("error={kind}: {message}. Hint: {hint}")
            }
            _ => format!("error={kind}: {message}"),
        }
    }
}

/// Fills in the one argument each prompt takes.
fn prompt(texts: &catalog::Edition, asked: Named) -> Outcome {
    let prompt = texts
        .prompts
        .iter()
        .find(|prompt| prompt.name == asked.name)
        .ok_or_else(|| Error::params(format!("unknown prompt {:?}", asked.name)))?;
    let given = asked.arguments.unwrap_or_default();
    let mut value = "";
    if let Some(argument) = prompt.arguments.first() {
        value = field(&given, &argument.name);
        if argument.required && value.is_empty() {
            return Err(Error::params(format!(
                "prompt {:?} needs the argument {:?}",
                prompt.name, argument.name
            )));
        }
    }
    if prompt.name == "whats_broken" && value.is_empty() {
        value = "1h";
    }
    let quoted = json!(value).to_string();
    let text = prompt
        .template
        .replace(catalog::PLACEHOLDER, &quoted[1..quoted.len() - 1]);
    let text = serde_json::value::RawValue::from_string(text);
    text.map(Cow::Owned)
        .map_err(|e| Error::new(Error::INTERNAL, e.to_string()))
}
