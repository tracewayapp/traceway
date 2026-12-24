//! The MCP server behind `traceway mcp` and the `/mcp` endpoints of a Traceway instance. It
//! answers from texts embedded in the binary, and its tools call the instance's API.
mod catalog;
pub mod message;
mod schema;
pub(super) mod stdio;
mod tools;

use super::*;
use catalog::Edition;
use message::{Error, Message, Outcome, Payload, Reply, params, result};
use plan::field;
use reqwest::blocking::Client;
use serde::Deserialize;
use std::{
    borrow::Cow,
    io::{BufRead, Write},
    time::Duration,
};

/// The revisions of MCP this server speaks, newest first.
pub const VERSIONS: [&str; 4] = ["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"];

enum Access {
    Profile(Box<Session>),
    Bearer {
        client: Client,
        endpoint: String,
        token: String,
    },
}

pub struct Server {
    access: Access,
    base: String,
    project: String,
    write: bool,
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
    ) -> std::result::Result<Self, reqwest::Error> {
        let client = Client::builder()
            .timeout(Duration::from_secs(40))
            .redirect(reqwest::redirect::Policy::none())
            .build()?;
        Ok(Self {
            access: Access::Bearer {
                client,
                endpoint,
                token,
            },
            base,
            project,
            write,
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
        let edition = self.edition();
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
                Ok(Cow::Borrowed(&edition.lists[method]))
            }
            "tools/call" => self.call(params(&message.params)?),
            "prompts/get" => prompt(edition, params(&message.params)?),
            "skills/get" => {
                let Resource { uri } = params(&message.params)?;
                let skill = edition.skills.get(&uri);
                let skill =
                    skill.ok_or_else(|| Error::params(format!("no skill is served at {uri:?}")))?;
                Ok(Cow::Borrowed(&skill.0))
            }
            "resources/read" => {
                let Resource { uri } = params(&message.params)?;
                let document = edition
                    .documents
                    .get(&uri)
                    .ok_or_else(|| Error::params("resource not found").with(json!({"uri": uri})))?;
                Ok(Cow::Borrowed(&document.0))
            }
            _ => Err(Error::method(method)),
        }
    }

    fn edition(&self) -> &'static Edition {
        catalog::edition(self.write, sre::is_cloud(&self.base))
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
        let mut hello = self.edition().initialize.clone();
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
        let tools = &self.edition().tools;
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
        let (kind, hint) = match failure.kind {
            "usage_error" => ("invalid_argument", ""),
            "token_expired" => (failure.kind, self.auth_hint.as_str()),
            "connection_failed" => (failure.kind, failure.hint.as_str()),
            kind => (kind, ""),
        };
        let mut text = format!("error={kind}: {}", failure.message);
        if !hint.is_empty() {
            text += &format!(". Hint: {hint}");
        }
        text
    }

    fn request(
        &mut self,
        method: &str,
        path: &str,
        params: &[(&str, &str)],
        body: Option<Value>,
    ) -> Result {
        match &mut self.access {
            Access::Profile(s) => s.method(method, path, params, body),
            Access::Bearer {
                client,
                endpoint,
                token,
            } => session::send_method(client, endpoint, path, token, params, body.as_ref(), method),
        }
    }
}

/// Fills in the one argument each prompt takes.
fn prompt(edition: &Edition, asked: Named) -> Outcome {
    let prompt = edition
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
