use super::*;
use prost::Message;
use std::io::Write;

#[derive(Message, Clone)]
pub(super) struct Pair {
    #[prost(int64, tag = "1")]
    pub key: i64,
    #[prost(int64, tag = "2")]
    pub value: i64,
}
#[derive(Message)]
struct Sample {
    #[prost(uint64, repeated, tag = "1")]
    locations: Vec<u64>,
    #[prost(int64, repeated, tag = "2")]
    values: Vec<i64>,
    #[prost(message, repeated, tag = "3")]
    labels: Vec<Pair>,
}
#[derive(Message)]
struct Location {
    #[prost(uint64, tag = "1")]
    id: u64,
    #[prost(message, repeated, tag = "4")]
    lines: Vec<Pair>,
}
#[derive(Message)]
struct Function {
    #[prost(uint64, tag = "1")]
    id: u64,
    #[prost(int64, tag = "2")]
    name: i64,
    #[prost(int64, tag = "3")]
    system: i64,
}
#[derive(Message)]
struct Profile {
    #[prost(message, repeated, tag = "1")]
    types: Vec<Pair>,
    #[prost(message, repeated, tag = "2")]
    samples: Vec<Sample>,
    #[prost(message, repeated, tag = "4")]
    locations: Vec<Location>,
    #[prost(message, repeated, tag = "5")]
    functions: Vec<Function>,
    #[prost(string, repeated, tag = "6")]
    strings: Vec<String>,
    #[prost(int64, tag = "9")]
    start: i64,
    #[prost(int64, tag = "10")]
    duration: i64,
}
pub fn decode(
    bytes: &[u8],
    mut batch: Batch,
    allow: &BTreeSet<String>,
    limit: usize,
) -> Result<Batch> {
    let p = super::parse::parse(bytes, limit)
        .map_err(|e| err(400, &format!("profiling: parse pprof: {e}")))?
        .ok_or_else(|| err(413, "request body exceeds the size limit"))?;
    batch.time(p.time_nanos, p.duration_nanos);
    for s in p.samples {
        let mut frames = vec![];
        for name in s.frames.iter().rev() {
            batch.charge(name)?;
            frames.push(name.clone())
        }
        let mut labels = Labels::new();
        for (key, value) in s.labels {
            if allow.contains(&key) {
                labels.entry(key).or_insert(value);
            }
        }
        for ((name, unit), &v) in p.types.iter().zip(&s.values) {
            batch.add(name, unit, &frames, &labels, v)?;
        }
    }
    Ok(batch)
}
pub fn download(service: &str, typ: &str, unit: &str, stacks: &Stacks) -> Result<Response> {
    if stacks.is_empty() {
        return Err(err(404, "no profile data for the selected range"));
    }
    let mut p = Profile {
        strings: vec![
            String::new(),
            typ.into(),
            if unit.is_empty() {
                "count".into()
            } else {
                unit.into()
            },
        ],
        types: vec![Pair { key: 1, value: 2 }],
        ..Default::default()
    };
    let mut ids = BTreeMap::new();
    for (frames, value) in stacks {
        let mut sample = Sample {
            values: vec![*value],
            ..Default::default()
        };
        for frame in frames.iter().rev() {
            let id = ids.entry(frame).or_insert_with(|| {
                let id = p.functions.len() as u64 + 1;
                let name = p.strings.len() as i64;
                p.strings.push(frame.clone());
                p.functions.push(Function {
                    id,
                    name,
                    system: name,
                });
                p.locations.push(Location {
                    id,
                    lines: vec![Pair {
                        key: id as i64,
                        value: 0,
                    }],
                });
                id
            });
            sample.locations.push(*id);
        }
        p.samples.push(sample)
    }
    let mut writer = flate2::write::GzEncoder::new(vec![], Default::default());
    writer.write_all(&p.encode_to_vec()).map_err(internal)?;
    let name: String = format!("{service}-{typ}")
        .chars()
        .map(|x| {
            if x.is_ascii_alphanumeric() || matches!(x, '-' | '_') {
                x
            } else {
                '_'
            }
        })
        .collect();
    let cd = format!("attachment; filename=\"{name}.pprof\"");
    Ok((
        [
            ("content-disposition", cd.as_str()),
            ("content-type", "application/octet-stream"),
        ],
        writer.finish().map_err(internal)?,
    )
        .into_response())
}
