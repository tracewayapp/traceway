//! pprof's protobuf, as far as it is read or written here.

use std::{
    collections::{BTreeMap, HashMap},
    io::Write,
};

use flate2::{Compression, write::GzEncoder};
use prost::Message;

use super::parse::{Profile, Sample};

/// The messages of pprof's profile.proto. Text is an index into the table of strings.
mod wire {
    #[derive(prost::Message)]
    pub struct Profile {
        #[prost(message, repeated, tag = "1")]
        pub types: Vec<ValueType>,
        #[prost(message, repeated, tag = "2")]
        pub samples: Vec<Sample>,
        #[prost(message, repeated, tag = "4")]
        pub locations: Vec<Location>,
        #[prost(message, repeated, tag = "5")]
        pub functions: Vec<Function>,
        #[prost(bytes = "vec", repeated, tag = "6")]
        pub strings: Vec<Vec<u8>>,
        /// One number. Two of them are two profiles, one after the other.
        #[prost(int64, repeated, packed = "false", tag = "9")]
        pub start: Vec<i64>,
        #[prost(int64, tag = "10")]
        pub duration: i64,
    }

    #[derive(Clone, Copy, prost::Message)]
    pub struct ValueType {
        #[prost(int64, tag = "1")]
        pub kind: i64,
        #[prost(int64, tag = "2")]
        pub unit: i64,
    }

    #[derive(prost::Message)]
    pub struct Sample {
        #[prost(uint64, repeated, tag = "1")]
        pub locations: Vec<u64>,
        #[prost(int64, repeated, tag = "2")]
        pub values: Vec<i64>,
        #[prost(message, repeated, tag = "3")]
        pub labels: Vec<Label>,
    }

    #[derive(Clone, Copy, prost::Message)]
    pub struct Label {
        #[prost(int64, tag = "1")]
        pub key: i64,
        /// 0 for a label with a number, which is not kept.
        #[prost(int64, tag = "2")]
        pub text: i64,
    }

    #[derive(prost::Message)]
    pub struct Location {
        #[prost(uint64, tag = "1")]
        pub id: u64,
        #[prost(message, repeated, tag = "4")]
        pub lines: Vec<Line>,
    }

    #[derive(Clone, Copy, prost::Message)]
    pub struct Line {
        #[prost(uint64, tag = "1")]
        pub function: u64,
    }

    #[derive(Clone, Copy, prost::Message)]
    pub struct Function {
        #[prost(uint64, tag = "1")]
        pub id: u64,
        #[prost(int64, tag = "2")]
        pub name: i64,
        #[prost(int64, tag = "3")]
        pub system_name: i64,
    }
}

pub(super) fn read(data: &[u8]) -> Result<Profile, String> {
    let profile = wire::Profile::decode(data).map_err(|_| "unrecognized profile format")?;
    if profile.start.len() > 1 {
        return Err("concatenated profiles detected".into());
    }
    if profile
        .strings
        .first()
        .is_some_and(|first| !first.is_empty())
    {
        return Err("the first string is not empty".into());
    }
    // Text can read as fields a profile does not know.
    if profile.types.is_empty() {
        return Err("missing sample type information".into());
    }
    let strings = profile.strings.iter();
    let strings: Vec<_> = strings
        .map(|text| String::from_utf8_lossy(text).into_owned())
        .collect();
    let text = |index: i64| {
        let index = usize::try_from(index).ok();
        index
            .filter(|&index| index < strings.len())
            .ok_or("it names a string it does not have")
    };

    let mut functions = HashMap::new();
    for function in &profile.functions {
        if function.id == 0
            || functions
                .insert(function.id, text(function.name)?)
                .is_some()
        {
            return Err(format!("function id {} is not unique", function.id));
        }
    }
    let mut ids = HashMap::new();
    let mut locations = Vec::with_capacity(profile.locations.len());
    for location in &profile.locations {
        if location.id == 0 || ids.insert(location.id, locations.len()).is_some() {
            return Err(format!("location id {} is not unique", location.id));
        }
        let lines = location.lines.iter();
        let names: Option<Vec<_>> = lines
            .map(|line| functions.get(&line.function).copied())
            .collect();
        locations.push(names.ok_or("a location has a line without a function")?);
    }
    let types = profile.types.iter();
    let types = types.map(|t| Ok((text(t.kind)?, text(t.unit)?)));
    let types = types.collect::<Result<_, &str>>()?;
    let mut samples = Vec::with_capacity(profile.samples.len());
    for sample in profile.samples {
        let stack = sample.locations.iter().map(|id| ids.get(id).copied());
        let stack: Option<_> = stack.collect();
        let labels = sample.labels.iter().filter(|label| label.text != 0);
        let labels = labels.map(|label| Ok((text(label.key)?, text(label.text)?)));
        samples.push(Sample {
            stack: stack.ok_or("a sample has a location that does not exist")?,
            values: sample.values,
            labels: labels.collect::<Result<_, &str>>()?,
        });
    }
    Ok(Profile {
        types,
        samples,
        locations,
        start: profile.start.first().copied().unwrap_or_default(),
        duration: profile.duration,
        strings,
    })
}

/// The gzipped profile of what `stacks`, each outermost first, add up to.
pub(super) fn write(
    kind: &str,
    unit: &str,
    stacks: &BTreeMap<Vec<String>, i64>,
) -> std::io::Result<Vec<u8>> {
    let unit = if unit.is_empty() { "count" } else { unit };
    let mut profile = wire::Profile {
        strings: ["", kind, unit].map(|text| text.as_bytes().to_vec()).into(),
        types: vec![wire::ValueType { kind: 1, unit: 2 }],
        ..Default::default()
    };
    let mut ids = HashMap::new();
    for (frames, &value) in stacks {
        let mut locations = Vec::with_capacity(frames.len());
        for frame in frames.iter().rev() {
            let id = *ids.entry(frame).or_insert_with(|| {
                let id = profile.functions.len() as u64 + 1;
                let name = profile.strings.len() as i64;
                profile.strings.push(frame.as_bytes().to_vec());
                profile.functions.push(wire::Function {
                    id,
                    name,
                    system_name: name,
                });
                profile.locations.push(wire::Location {
                    id,
                    lines: vec![wire::Line { function: id }],
                });
                id
            });
            locations.push(id);
        }
        profile.samples.push(wire::Sample {
            locations,
            values: vec![value],
            labels: Vec::new(),
        });
    }
    let mut gzip = GzEncoder::new(Vec::new(), Compression::default());
    gzip.write_all(&profile.encode_to_vec())?;
    gzip.finish()
}
