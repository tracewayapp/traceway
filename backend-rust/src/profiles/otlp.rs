use super::*;
use opentelemetry_proto::tonic::{
    common::v1::{AnyValue, any_value::Value as Field},
    resource::v1::Resource,
};
use prost::Message;

#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Export {
    #[prost(message, repeated, tag = "1")]
    resource_profiles: Vec<Group>,
    #[prost(message, optional, tag = "2")]
    dictionary: Option<Dictionary>,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Group {
    #[prost(message, optional, tag = "1")]
    resource: Option<Resource>,
    #[prost(message, repeated, tag = "2")]
    scope_profiles: Vec<Scope>,
}
#[derive(Message, Deserialize)]
#[serde(default)]
struct Scope {
    #[prost(message, repeated, tag = "2")]
    profiles: Vec<Profile>,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Dictionary {
    #[prost(message, repeated, tag = "2")]
    location_table: Vec<Location>,
    #[prost(message, repeated, tag = "3")]
    function_table: Vec<Function>,
    #[prost(string, repeated, tag = "5")]
    string_table: Vec<String>,
    #[prost(message, repeated, tag = "6")]
    attribute_table: Vec<Attribute>,
    #[prost(message, repeated, tag = "7")]
    stack_table: Vec<Stack>,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Stack {
    #[prost(int32, repeated, tag = "1")]
    location_indices: Vec<i32>,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Location {
    #[prost(message, repeated, tag = "3")]
    lines: Vec<Line>,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Line {
    #[prost(int32, tag = "1")]
    function_index: i32,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Function {
    #[prost(int32, tag = "1")]
    name_strindex: i32,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Attribute {
    #[prost(int32, tag = "1")]
    key_strindex: i32,
    #[prost(message, optional, tag = "2")]
    value: Option<AnyValue>,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Kind {
    #[prost(int32, tag = "1")]
    type_strindex: i32,
    #[prost(int32, tag = "2")]
    unit_strindex: i32,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Profile {
    #[prost(message, optional, tag = "1")]
    sample_type: Option<Kind>,
    #[prost(message, repeated, tag = "2")]
    samples: Vec<Sample>,
    #[prost(fixed64, tag = "3")]
    time_unix_nano: u64,
    #[prost(uint64, tag = "4")]
    duration_nano: u64,
}
#[derive(Message, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Sample {
    #[prost(int32, tag = "1")]
    stack_index: i32,
    #[prost(int32, repeated, tag = "2")]
    attribute_indices: Vec<i32>,
    #[prost(int64, repeated, tag = "4")]
    values: Vec<i64>,
    #[prost(fixed64, repeated, tag = "5")]
    timestamps_unix_nano: Vec<u64>,
}
fn normalize(v: &mut Value) {
    match v {
        Value::Array(a) => a.iter_mut().for_each(normalize),
        Value::Object(o) => {
            for (k, v) in o {
                if matches!(
                    k.as_str(),
                    "timeUnixNano"
                        | "durationNano"
                        | "values"
                        | "timestampsUnixNano"
                        | "resourceProfiles"
                        | "scopeProfiles"
                        | "profiles"
                        | "samples"
                ) {
                    normalize(v)
                }
            }
        }
        Value::String(s) => {
            if let Ok(n) = s.parse::<i64>() {
                *v = json!(n)
            }
        }
        _ => (),
    }
}
fn string(attr: &Option<AnyValue>) -> Option<&String> {
    match attr.as_ref()?.value.as_ref()? {
        Field::StringValue(v) => Some(v),
        _ => None,
    }
}
pub fn decode(data: &[u8], protobuf: bool, allow: &BTreeSet<String>) -> Result<Vec<Batch>> {
    let request = if protobuf {
        let fail = |e: &str| err(400, &format!("profiling: unmarshal otlp profiles: {e}"));
        let clean = crate::protowire::check(&crate::protowire::PROFILES, data).map_err(fail)?;
        Export::decode(&clean[..]).map_err(|_| fail(crate::protowire::DECODE))?
    } else {
        let mut v = ingest::otlp_json(data, false)?;
        normalize(&mut v);
        serde_json::from_value(v).map_err(|_| ingest::shape::<Export>(data, false))?
    };
    let mut batches = vec![];
    let Some(d) = request.dictionary else {
        return Ok(batches);
    };
    let name = |i: i32| {
        d.string_table
            .get(i as usize)
            .map(String::as_str)
            .unwrap_or_default()
    };
    let mut remaining = MAX_EXPANDED;
    for group in request.resource_profiles {
        let service = group
            .resource
            .iter()
            .flat_map(|x| &x.attributes)
            .find(|kv| kv.key == "service.name")
            .and_then(|kv| string(&kv.value))
            .cloned()
            .unwrap_or_default();
        for profile in group.scope_profiles.into_iter().flat_map(|x| x.profiles) {
            let Some(t) = profile.sample_type else {
                continue;
            };
            let mut batch = Batch {
                service: service.clone(),
                remaining,
                ..Default::default()
            };
            batch.time(profile.time_unix_nano as i64, profile.duration_nano as i64);
            for sample in profile.samples {
                let Some(stack) = d
                    .stack_table
                    .get(sample.stack_index as usize)
                    .filter(|_| sample.stack_index > 0)
                else {
                    continue;
                };
                let mut frames = vec![];
                for i in stack.location_indices.iter().rev().filter(|i| **i > 0) {
                    batch.charge("")?;
                    if let Some(loc) = d.location_table.get(*i as usize) {
                        for line in loc.lines.iter().rev() {
                            if let Some(f) = d
                                .function_table
                                .get(line.function_index as usize)
                                .filter(|_| line.function_index > 0)
                            {
                                let n = name(f.name_strindex);
                                batch.charge(n)?;
                                if !n.is_empty() {
                                    frames.push(n.to_owned());
                                }
                            }
                        }
                    }
                }
                let mut labels = Labels::new();
                for i in sample.attribute_indices {
                    if let Some(a) = d.attribute_table.get(i as usize)
                        && let Some(v) = string(&a.value)
                        && allow.contains(name(a.key_strindex))
                    {
                        batch.charge(v)?;
                        labels.insert(name(a.key_strindex).into(), v.clone());
                    }
                }
                let value = if sample.values.is_empty() {
                    sample.timestamps_unix_nano.len() as i64
                } else {
                    sample.values.into_iter().fold(0i64, i64::wrapping_add)
                };
                batch.add(
                    name(t.type_strindex),
                    name(t.unit_strindex),
                    &frames,
                    &labels,
                    value,
                )?;
            }
            remaining = batch.remaining;
            batches.push(batch);
        }
    }
    Ok(batches)
}
