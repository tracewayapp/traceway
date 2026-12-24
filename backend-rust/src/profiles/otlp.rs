//! Profiles as OpenTelemetry sends them, whose signal is still in development.

use std::collections::BTreeSet;

use opentelemetry_proto::tonic::{
    common::v1::{AnyValue, any_value::Value as Field},
    resource::v1::Resource,
};
use prost::Message;

use super::{
    Labels,
    batch::{Batch, MAX_EXPANDED},
};
use crate::error::{Result, err};

#[derive(Message)]
struct Export {
    #[prost(message, repeated, tag = "1")]
    resource_profiles: Vec<Group>,
    #[prost(message, optional, tag = "2")]
    dictionary: Option<Dictionary>,
}
#[derive(Message)]
struct Group {
    #[prost(message, optional, tag = "1")]
    resource: Option<Resource>,
    #[prost(message, repeated, tag = "2")]
    scope_profiles: Vec<Scope>,
}
#[derive(Message)]
struct Scope {
    #[prost(message, repeated, tag = "2")]
    profiles: Vec<Profile>,
}
#[derive(Message)]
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
#[derive(Message)]
struct Stack {
    #[prost(int32, repeated, tag = "1")]
    location_indices: Vec<i32>,
}
#[derive(Message)]
struct Location {
    #[prost(message, repeated, tag = "3")]
    lines: Vec<Line>,
}
#[derive(Message)]
struct Line {
    #[prost(int32, tag = "1")]
    function_index: i32,
}
#[derive(Message)]
struct Function {
    #[prost(int32, tag = "1")]
    name_strindex: i32,
}
#[derive(Message)]
struct Attribute {
    #[prost(int32, tag = "1")]
    key_strindex: i32,
    #[prost(message, optional, tag = "2")]
    value: Option<AnyValue>,
}
#[derive(Message)]
struct Kind {
    #[prost(int32, tag = "1")]
    type_strindex: i32,
    #[prost(int32, tag = "2")]
    unit_strindex: i32,
}
#[derive(Message)]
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
#[derive(Message)]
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
fn string(attr: &Option<AnyValue>) -> Option<&String> {
    match attr.as_ref()?.value.as_ref()? {
        Field::StringValue(v) => Some(v),
        _ => None,
    }
}
pub fn decode(data: &[u8], protobuf: bool, allow: &BTreeSet<String>) -> Result<Vec<Batch>> {
    let fail = |e: &str| err(400, &format!("profiling: unmarshal otlp profiles: {e}"));
    let schema = &crate::protowire::PROFILES;
    let wire = if protobuf {
        crate::protowire::check(schema, data).map_err(fail)?
    } else {
        crate::protojson::decode(schema, data, false).map_err(|e| err(400, &e))?
    };
    let request = Export::decode(&wire[..]).map_err(|_| fail(crate::protowire::DECODE))?;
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
            .map_or("", String::as_str);
        for profile in group.scope_profiles.into_iter().flat_map(|x| x.profiles) {
            let Some(t) = profile.sample_type else {
                continue;
            };
            let mut batch = Batch::new(service, "", "");
            batch.remaining = remaining;
            batch.taken(profile.time_unix_nano as i64, profile.duration_nano as i64);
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
