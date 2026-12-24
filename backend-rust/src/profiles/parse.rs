//! Reads what pprof writes: its protobuf, gzipped or not, and the formats before it.

use super::{legacy, pprof};

/// A profile. Names are indexes into `strings`.
#[derive(Default, Debug)]
pub(super) struct Profile {
    pub strings: Vec<String>,
    /// The name and the unit of each value a sample has.
    pub types: Vec<(usize, usize)>,
    pub samples: Vec<Sample>,
    /// The functions at each location, the innermost first.
    pub locations: Vec<Vec<usize>>,
    /// Both in nanoseconds.
    pub start: i64,
    pub duration: i64,
}

#[derive(Default, Debug)]
pub(super) struct Sample {
    /// Indexes into the locations, the innermost first.
    pub stack: Vec<usize>,
    pub values: Vec<i64>,
    pub labels: Vec<(usize, usize)>,
}

impl Profile {
    /// The names of the functions `sample` was in, the innermost first.
    pub fn frames(&self, sample: &Sample) -> impl DoubleEndedIterator<Item = &str> {
        let functions = sample.stack.iter().flat_map(|&at| &self.locations[at]);
        functions.map(|&name| self.strings[name].as_str())
    }
}

/// Reads an upload, or nothing when it is over `limit` decompressed.
pub fn parse(data: &[u8], limit: usize) -> Result<Option<Profile>, String> {
    let unzipped;
    let data = if data.starts_with(&[0x1f, 0x8b]) {
        match super::gunzip::read_all(data, limit)
            .map_err(|e| format!("decompressing profile: {}", e.1))?
        {
            Some(d) => unzipped = d,
            None => return Ok(None),
        }
        &unzipped[..]
    } else {
        data
    };
    if data.is_empty() {
        return Err("parsing profile: empty input file".into());
    }
    let profile = match pprof::read(data) {
        Ok(profile) => profile,
        Err(error) => legacy::parse(data)
            .unwrap_or(Err(error))
            .map_err(|e| format!("parsing profile: {e}"))?,
    };
    let types = profile.types.len();
    if let Some(sample) = profile.samples.iter().find(|s| s.values.len() != types) {
        let values = sample.values.len();
        return Err(format!(
            "malformed profile: a sample has {values} values, not {types}"
        ));
    }
    Ok(Some(profile))
}
