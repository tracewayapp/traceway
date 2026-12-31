//! JSON-RPC 2.0 messages, as MCP exchanges them.
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json, value::RawValue};
use std::borrow::Cow;

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
#[serde(untagged)]
pub enum Id {
    Number(serde_json::Number),
    Text(String),
}

#[derive(Debug, Deserialize)]
enum Version {
    #[serde(rename = "2.0")]
    V2,
}

/// A request, or a notification when it has no id. A message without a method answers a request
/// of the server's, and this server sends none.
#[derive(Debug, Deserialize)]
pub struct Message {
    #[allow(dead_code)]
    jsonrpc: Version,
    pub id: Option<Id>,
    pub method: Option<String>,
    #[serde(default)]
    pub params: Value,
}

impl Message {
    /// The id and method of a request that waits for an answer.
    pub fn request(&self) -> Option<(&Id, &str)> {
        self.id.as_ref().zip(self.method.as_deref())
    }

    /// The protocol version a request names for itself, as revisions without sessions have it.
    pub fn version(&self) -> Option<&str> {
        self.params["_meta"]["io.modelcontextprotocol/protocolVersion"].as_str()
    }
}

/// What a client sends at once: one message, or a batch in the revisions that have them.
#[derive(Debug)]
pub enum Payload {
    One(Message),
    Batch(Vec<Message>),
}

const MAX_BATCH: usize = 64;

impl Payload {
    pub fn read(json: &[u8]) -> Result<Self, Error> {
        let value: Value =
            serde_json::from_slice(json).map_err(|e| Error::new(Error::PARSE, e.to_string()))?;
        if let Some(items) = value.as_array()
            && items.len() > MAX_BATCH
        {
            return Err(Error::new(
                Error::INVALID_REQUEST,
                format!("batch exceeds maximum of {MAX_BATCH} requests"),
            ));
        }
        let read = if value.is_array() {
            serde_json::from_value(value).map(Self::Batch)
        } else {
            serde_json::from_value(value).map(Self::One)
        };
        match read {
            Ok(Self::Batch(messages)) if messages.is_empty() => {
                Err(Error::new(Error::INVALID_REQUEST, "empty batch"))
            }
            Ok(payload) => Ok(payload),
            Err(e) => Err(Error::new(Error::INVALID_REQUEST, e.to_string())),
        }
    }

    pub fn messages(&self) -> &[Message] {
        match self {
            Self::One(message) => std::slice::from_ref(message),
            Self::Batch(messages) => messages,
        }
    }
}

/// Whether a revision of MCP lets clients send several messages at once.
pub fn has_batches(version: &str) -> bool {
    matches!(version, "2025-03-26" | "2024-11-05")
}

/// The result of a method. Most are answers embedded in the binary.
pub type Outcome = Result<Cow<'static, RawValue>, Error>;

#[derive(Debug, Serialize)]
pub struct Error {
    code: i32,
    message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    data: Option<Value>,
}

impl Error {
    pub const PARSE: i32 = -32700;
    pub const INVALID_REQUEST: i32 = -32600;
    pub const METHOD_NOT_FOUND: i32 = -32601;
    pub const INVALID_PARAMS: i32 = -32602;
    pub const INTERNAL: i32 = -32603;
    pub const UNSUPPORTED_VERSION: i32 = -32022;

    pub fn new(code: i32, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
            data: None,
        }
    }

    pub fn params(message: impl Into<String>) -> Self {
        Self::new(Self::INVALID_PARAMS, message)
    }

    pub fn method(name: &str) -> Self {
        Self::new(
            Self::METHOD_NOT_FOUND,
            format!("method not found: {name:?}"),
        )
    }

    /// Tells a client which revisions to fall back to.
    pub fn version(requested: &str) -> Self {
        Self::new(
            Self::UNSUPPORTED_VERSION,
            format!("protocol version {requested:?} is not supported by this server"),
        )
        .with(json!({"supported": super::VERSIONS, "requested": requested}))
    }

    pub fn with(self, data: Value) -> Self {
        Self {
            data: Some(data),
            ..self
        }
    }
}

#[derive(Debug, Serialize)]
pub struct Reply {
    jsonrpc: &'static str,
    id: Option<Id>,
    #[serde(skip_serializing_if = "Option::is_none")]
    result: Option<Cow<'static, RawValue>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<Error>,
}

impl Reply {
    pub fn new(id: Id, outcome: Outcome) -> Self {
        let (result, error) = match outcome {
            Ok(result) => (Some(result), None),
            Err(error) => (None, Some(error)),
        };
        Self {
            jsonrpc: "2.0",
            id: Some(id),
            result,
            error,
        }
    }

    /// Refuses a payload as a whole. `id` is that of the request, when it could be read.
    pub fn refusal(id: Option<Id>, error: Error) -> Self {
        Self {
            jsonrpc: "2.0",
            id,
            result: None,
            error: Some(error),
        }
    }
}

impl std::fmt::Display for Reply {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        f.write_str(&serde_json::to_string(self).map_err(|_| std::fmt::Error)?)
    }
}

/// Reads the parameters of a method. Those of a method that needs none may be missing.
pub(super) fn params<T: DeserializeOwned>(params: &Value) -> Result<T, Error> {
    let given = match params {
        Value::Null => json!({}),
        given => given.clone(),
    };
    serde_json::from_value(given).map_err(|e| Error::params(format!("invalid params: {e}")))
}

/// A result built for one request.
pub(super) fn result(value: &Value) -> Outcome {
    serde_json::value::to_raw_value(value)
        .map(Cow::Owned)
        .map_err(|e| Error::new(Error::INTERNAL, e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn code(json: &str) -> i32 {
        Payload::read(json.as_bytes()).unwrap_err().code
    }

    #[test]
    fn reads_requests_notifications_and_batches() {
        let one = Payload::read(br#"{"jsonrpc":"2.0","id":"a","method":"ping"}"#).unwrap();
        assert_eq!(
            one.messages()[0].request(),
            Some((&Id::Text("a".into()), "ping"))
        );
        let batch = br#"[{"jsonrpc":"2.0","method":"notifications/initialized"},
            {"jsonrpc":"2.0","id":4,"result":{}}]"#;
        let batch = Payload::read(batch).unwrap();
        assert!(matches!(&batch, Payload::Batch(messages) if messages.len() == 2));
        assert!(batch.messages().iter().all(|m| m.request().is_none()));
    }

    #[test]
    fn refuses_what_is_not_json_rpc() {
        assert_eq!(code("{"), Error::PARSE);
        for json in [
            "1",
            "[]",
            "{}",
            r#"{"jsonrpc":"1.0","id":1,"method":"ping"}"#,
            r#"{"jsonrpc":"2.0","id":true,"method":"ping"}"#,
        ] {
            assert_eq!(code(json), Error::INVALID_REQUEST, "{json}");
        }
    }

    #[test]
    fn writes_replies() {
        let outcome = Err(Error::method("nope"));
        assert_eq!(
            Reply::new(Id::Number(7.into()), outcome).to_string(),
            r#"{"jsonrpc":"2.0","id":7,"error":{"code":-32601,"message":"method not found: \"nope\""}}"#
        );
        let outcome = result(&json!({"a": 1}));
        assert_eq!(
            Reply::new(Id::Text("x".into()), outcome).to_string(),
            r#"{"jsonrpc":"2.0","id":"x","result":{"a":1}}"#
        );
    }
}
