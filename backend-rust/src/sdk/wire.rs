use super::*;
use opentelemetry_proto::tonic::common::v1::{AnyValue, KeyValue, any_value::Value as Field};
use prost::Message;
use std::io::Read;

#[derive(Message)]
struct Agent {
    #[prost(bytes, tag = "1")]
    id: Vec<u8>,
    #[prost(message, optional, tag = "3")]
    description: Option<Description>,
    #[prost(uint64, tag = "4")]
    capabilities: u64,
    #[prost(message, optional, tag = "7")]
    status: Option<Status>,
    #[prost(message, optional, tag = "9")]
    disconnect: Option<()>,
    #[prost(uint64, tag = "10")]
    flags: u64,
}
#[derive(Message)]
struct Description {
    #[prost(message, repeated, tag = "1")]
    identifying: Vec<KeyValue>,
    #[prost(message, repeated, tag = "2")]
    other: Vec<KeyValue>,
}
#[derive(Message)]
struct Status {
    #[prost(bytes, tag = "1")]
    hash: Vec<u8>,
    #[prost(int32, tag = "2")]
    status: i32,
}
#[derive(Message)]
struct Reply {
    #[prost(bytes, tag = "1")]
    id: Vec<u8>,
    #[prost(message, optional, tag = "2")]
    error: Option<Failure>,
    #[prost(message, optional, tag = "3")]
    config: Option<Remote>,
    #[prost(message, optional, tag = "4")]
    settings: Option<Offers>,
    #[prost(uint64, tag = "6")]
    flags: u64,
    #[prost(uint64, tag = "7")]
    capabilities: u64,
    #[prost(message, optional, tag = "8")]
    assigned: Option<Identification>,
}
#[derive(Message)]
struct Failure {
    #[prost(int32, tag = "1")]
    code: i32,
    #[prost(string, tag = "2")]
    message: String,
    #[prost(message, optional, tag = "3")]
    retry: Option<RetryInfo>,
}
#[derive(Message)]
struct RetryInfo {
    #[prost(uint64, tag = "1")]
    nanoseconds: u64,
}
#[derive(Message)]
struct Identification {
    #[prost(bytes, tag = "1")]
    uid: Vec<u8>,
}
#[derive(Message)]
struct Offers {
    #[prost(bytes, tag = "1")]
    hash: Vec<u8>,
    #[prost(message, optional, tag = "2")]
    opamp: Option<Heartbeat>,
}
#[derive(Message)]
struct Heartbeat {
    #[prost(uint64, tag = "4")]
    interval: u64,
}
#[derive(Message)]
struct Remote {
    #[prost(message, optional, tag = "1")]
    config: Option<Config>,
    #[prost(bytes, tag = "2")]
    hash: Vec<u8>,
}
#[derive(Message)]
struct Config {
    #[prost(map = "string, message", tag = "1")]
    files: HashMap<String, File>,
}
#[derive(Message, PartialEq)]
struct File {
    #[prost(bytes, tag = "1")]
    body: Vec<u8>,
    #[prost(string, tag = "2")]
    content_type: String,
}
impl Reply {
    fn response(self) -> Response {
        let status = match &self.error {
            Some(Failure { code: 2, .. }) => StatusCode::SERVICE_UNAVAILABLE,
            Some(_) => StatusCode::BAD_REQUEST,
            None => StatusCode::OK,
        };
        gobind::data(
            status.as_u16(),
            "application/x-protobuf",
            self.encode_to_vec(),
        )
    }
    fn bad(message: &str) -> Response {
        Self {
            error: Some(Failure {
                code: 1,
                message: message.into(),
                retry: None,
            }),
            ..Default::default()
        }
        .response()
    }
}
fn scalar(v: &AnyValue) -> Option<String> {
    Some(match v.value.as_ref()? {
        Field::StringValue(s) => s.clone(),
        Field::BoolValue(b) => b.to_string(),
        Field::IntValue(n) => n.to_string(),
        Field::DoubleValue(n) => ingest::go_float(*n),
        _ => return None,
    })
}
// An array is matched as the JSON text of its scalar items, and dropped when that passes 1024 bytes.
fn attribute(v: &AnyValue) -> Option<String> {
    let Some(Field::ArrayValue(items)) = v.value.as_ref() else {
        return scalar(v).filter(|s| s.len() <= 1024);
    };
    let mut out = String::from("[");
    for item in &items.values {
        let Some(s) = scalar(item) else { continue };
        if out.len() + s.len() + 3 > 1024 {
            return None;
        }
        let encoded = ingest::go_json(&AnyValue {
            value: Some(Field::StringValue(s)),
        });
        if out.len() > 1 {
            out.push(',');
        }
        out += &encoded;
        if out.len() + 1 > 1024 {
            return None;
        }
    }
    out.push(']');
    Some(out)
}
/// Identifying attributes win over non-identifying ones of the same key, which only fill what is left of the limit.
fn flatten(d: Description) -> Query {
    let mut attrs = Query::new();
    let add = |kvs: Vec<KeyValue>,
               kept: Option<&std::collections::HashSet<String>>,
               attrs: &mut Query| {
        for kv in kvs {
            if kept.is_some_and(|k| k.contains(&kv.key)) || kv.key.is_empty() || kv.key.len() > 128
            {
                continue;
            }
            if !attrs.contains_key(&kv.key) && attrs.len() >= 128 {
                continue;
            }
            if let Some(value) = kv.value.as_ref().and_then(attribute) {
                attrs.insert(kv.key, value);
            }
        }
    };
    add(d.identifying, None, &mut attrs);
    let kept = attrs.keys().cloned().collect();
    add(d.other, Some(&kept), &mut attrs);
    attrs
}
pub fn poll(app: &App, c: &Call) -> Result<Response> {
    let project = c.ingest_project.as_ref().ok_or(err(401, ""))?;
    let p = &project.id;
    if !c.protobuf {
        return Err(err(
            415,
            "OpAMP over HTTP needs Content-Type: application/x-protobuf; WebSocket is not supported",
        ));
    }
    check(&*app.read()?, p).map_err(|e| match e.0 {
        403 => err(
            403,
            "OpAMP is only available for browser, Flutter, iOS, Android and React Native projects",
        ),
        _ => e,
    })?;
    if gobind::cut().is_some() {
        return Ok(Reply::bad("unreadable body"));
    }
    let mut bytes = vec![];
    let raw = if c.gzip {
        if flate2::read::MultiGzDecoder::new(c.body.as_slice())
            .take(65537)
            .read_to_end(&mut bytes)
            .is_err()
        {
            return Ok(Reply::bad("unreadable body"));
        }
        if bytes.len() > 65536 {
            return Err(err(413, ""));
        }
        bytes.as_slice()
    } else {
        c.body.as_slice()
    };
    let Ok(msg) = Agent::decode(raw) else {
        return Ok(Reply::bad("body is not an AgentToServer message"));
    };
    let Ok(mut uid) = Uuid::from_slice(&msg.id) else {
        return Ok(Reply::bad(
            "instance_uid must be 16 bytes and match the OpAMP-Instance-UID header",
        ));
    };
    if !c.uid.is_empty() && Uuid::parse_str(&c.uid) != Ok(uid) {
        return Ok(Reply::bad(
            "instance_uid must be 16 bytes and match the OpAMP-Instance-UID header",
        ));
    }
    let mut response = Reply {
        id: msg.id,
        capabilities: 35,
        ..Default::default()
    };
    if msg.flags & 1 != 0 {
        uid = Uuid::now_v7();
        response.assigned = Some(Identification {
            uid: uid.as_bytes().to_vec(),
        });
    }
    if msg.disconnect.is_some() {
        return Ok(response.response());
    }
    let Some(d) = msg.description else {
        response.flags = 1;
        return Ok(response.response());
    };
    let attrs = flatten(d);
    let allowed = companion::permission(project.org);
    let db = app.read()?;
    let Ok(result) = evaluate(&db, p, &attrs, &uid, allowed) else {
        response.error = Some(Failure {
            code: 2,
            message: "remote config is temporarily unavailable".into(),
            retry: Some(RetryInfo {
                nanoseconds: 60_000_000_000,
            }),
        });
        return Ok(response.response());
    };
    let interval = result["heartbeatIntervalSeconds"].as_u64().unwrap_or(300);
    response.settings = Some(Offers {
        hash: Sha256::digest(interval.to_string()).to_vec(),
        opamp: Some(Heartbeat { interval }),
    });
    if msg.capabilities & 2 != 0 {
        let status = msg.status.unwrap_or_default();
        let body = policy::render("settings", &result["settings"]).into_bytes();
        let hash = Sha256::digest(&body).to_vec();
        let applied = status.hash == hash && status.status == 1;
        if status.hash != hash {
            let file = File {
                body,
                content_type: "application/json".to_string(),
            };
            response.config = Some(Remote {
                config: Some(Config {
                    files: HashMap::from([("traceway".into(), file)]),
                }),
                hash,
            })
        }
        for id in array(&result["matchedCaptures"])
            .iter()
            .filter_map(Value::as_str)
        {
            app.progress.mark(p, id, progress::Stage::Delivered);
            if applied {
                app.progress.mark(p, id, progress::Stage::Applied);
            }
        }
    }
    Ok(response.response())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn kv(key: &str, value: Field) -> KeyValue {
        KeyValue {
            key: key.into(),
            value: Some(AnyValue { value: Some(value) }),
            ..Default::default()
        }
    }
    #[test]
    fn flattens_like_go() {
        use opentelemetry_proto::tonic::common::v1::ArrayValue;
        let array = |values: Vec<Field>| {
            Field::ArrayValue(ArrayValue {
                values: values
                    .into_iter()
                    .map(|v| AnyValue { value: Some(v) })
                    .collect(),
            })
        };
        let attrs = flatten(Description {
            identifying: vec![
                kv("service.version", Field::StringValue("1".into())),
                kv("service.version", Field::StringValue("2".into())),
                kv("ratio", Field::DoubleValue(2.0)),
                kv("raw", Field::BytesValue(b"x".to_vec())),
            ],
            other: vec![
                kv("service.version", Field::StringValue("3".into())),
                kv(
                    "list",
                    array(vec![
                        Field::IntValue(5),
                        Field::StringValue("<a>".into()),
                        Field::BytesValue(b"y".to_vec()),
                        Field::DoubleValue(1e8),
                    ]),
                ),
                kv("long", array(vec![Field::StringValue("x".repeat(1100))])),
            ],
        });
        assert_eq!(attrs.get("service.version").map(String::as_str), Some("2"));
        assert_eq!(attrs.get("ratio").map(String::as_str), Some("2"));
        assert_eq!(
            attrs.get("list").map(String::as_str),
            Some(r#"["5","\u003ca\u003e","1e+08"]"#)
        );
        assert!(!attrs.contains_key("raw"));
        assert!(!attrs.contains_key("long"));
    }
}
