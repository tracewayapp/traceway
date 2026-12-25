//! Profiles as OpenTelemetry sends them, whose signal is still in development.

use std::collections::{BTreeSet, HashMap, hash_map::Entry};

use opentelemetry_proto::tonic::{
    common::v1::{AnyValue, any_value::Value as Field},
    resource::v1::Resource,
};
use prost::Message;

use super::batch::{self, Batch, MAX_EXPANDED};
use crate::{
    error::Result,
    ingest::{otlp, schema::PROFILES_REQUEST},
    models::profile::Labels,
};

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

impl Dictionary {
    fn name(&self, at: i32) -> &str {
        let name = self.string_table.get(at as usize);
        name.map(String::as_str).unwrap_or_default()
    }

    /// The names of the functions on a stack, whose memory `batch` pays for.
    fn stack(&self, at: i32, batch: &mut Batch) -> Result<batch::Stack> {
        let mut frames = vec![];
        let stack = self.stack_table.get(at as usize).filter(|_| at > 0);
        let locations = stack.map_or(&[][..], |stack| &stack.location_indices);
        for &at in locations.iter().rev().filter(|at| **at > 0) {
            batch.charge("")?;
            let location = self.location_table.get(at as usize);
            for line in location
                .iter()
                .flat_map(|location| location.lines.iter().rev())
            {
                let at = line.function_index;
                let function = self.function_table.get(at as usize).filter(|_| at > 0);
                let name = function.map_or("", |function| self.name(function.name_strindex));
                if !name.is_empty() {
                    batch.charge(name)?;
                    frames.push(name.to_owned());
                }
            }
        }
        Ok(batch::Stack::new(frames))
    }
}

pub fn decode(data: &[u8], protobuf: bool, allow: &BTreeSet<String>) -> Result<Vec<Batch>> {
    let request: Export = otlp::decode(&PROFILES_REQUEST, data, protobuf)?;
    let mut batches = vec![];
    let Some(d) = request.dictionary else {
        return Ok(batches);
    };
    let name = |i| d.name(i);
    let mut remaining = MAX_EXPANDED;
    let mut stacks = HashMap::new();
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
                let stack = match stacks.entry(sample.stack_index) {
                    Entry::Occupied(known) => known.into_mut(),
                    Entry::Vacant(new) => new.insert(d.stack(sample.stack_index, &mut batch)?),
                };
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
                    stack,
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
