use super::*;
use opentelemetry_proto::tonic::common::v1::KeyValue;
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
        let status = if self.error.is_some() {
            StatusCode::BAD_REQUEST
        } else {
            StatusCode::OK
        };
        (
            status,
            [("content-type", "application/x-protobuf")],
            self.encode_to_vec(),
        )
            .into_response()
    }
    fn bad(message: &str) -> Response {
        Self {
            error: Some(Failure {
                code: 1,
                message: message.into(),
            }),
            ..Default::default()
        }
        .response()
    }
}
fn flatten(d: Description) -> Query {
    let mut attrs = Query::new();
    for pair in d.identifying.into_iter().chain(d.other) {
        if attrs.len() == 128 {
            break;
        }
        if pair.key.is_empty() || pair.key.len() > 128 || attrs.contains_key(&pair.key) {
            continue;
        }
        let Some(value) = pair.value else { continue };
        let s = match ingest::value(&value) {
            Value::String(s) => s,
            Value::Null | Value::Object(_) => continue,
            Value::Array(values) => {
                let mut out = String::from("[");
                for v in values {
                    if v.is_null() || v.is_array() || v.is_object() {
                        continue;
                    }
                    let item = v.to_string();
                    if out.len() + item.len() + 2 > 1024 {
                        break;
                    }
                    if out.len() > 1 {
                        out.push(',')
                    }
                    out.push_str(&item)
                }
                out.push(']');
                out
            }
            other => other.to_string(),
        };
        if s.len() <= 1024 {
            attrs.insert(pair.key, s);
        }
    }
    attrs
}
pub fn poll(app: &App, c: &Call) -> Result<Response> {
    let p = &c.ingest_project.as_ref().ok_or(err(401, ""))?.0;
    if !c.protobuf {
        return Err(err(
            415,
            "OpAMP over HTTP needs Content-Type: application/x-protobuf; WebSocket is not supported",
        ));
    }
    check(&*app.db()?, p)?;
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
    let db = app.db()?;
    let result = evaluate(&db, p, &attrs, &uid).map_err(|_| err(503, ""))?;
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
            let t = now();
            db.execute("UPDATE sdk_captures SET delivered_at=coalesce(delivered_at,?), applied_at=coalesce(applied_at,?) WHERE project_id=? AND id=? AND (delivered_at IS NULL OR (applied_at IS NULL AND ?))",params![t,applied.then_some(&t),p,id,applied])?;
        }
    }
    Ok(response.response())
}
