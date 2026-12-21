//! github.com/google/pprof/profile's Parse: gzip, the protobuf decoder and its postDecode, the
//! legacy text and binary formats, and CheckValid, with the errors they return.

use std::collections::HashMap;

/// What the ingest reads from a parsed profile.
#[derive(Default, Debug)]
pub struct Parsed {
    pub types: Vec<(String, String)>,
    pub samples: Vec<Sample>,
    pub time_nanos: i64,
    pub duration_nanos: i64,
}

#[derive(Default, Debug)]
pub struct Sample {
    /// Function names, leaf first, of the lines that name a function.
    pub frames: Vec<String>,
    pub values: Vec<i64>,
    /// String labels in the order they appear, as Go's Label map holds them per key.
    pub labels: Vec<(String, String)>,
}

/// ParseData; Ok(None) when the decompressed profile passes `limit`.
pub fn parse(data: &[u8], limit: usize) -> Result<Option<Parsed>, String> {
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
    let profile = match uncompressed(data) {
        Ok(p) => Ok(p),
        Err(e @ (Fail::NoData | Fail::Concat)) => Err(e.to_string()),
        Err(_) => super::legacy::parse(data),
    }
    .map_err(|e| format!("parsing profile: {e}"))?;
    profile
        .check_valid()
        .map_err(|e| format!("malformed profile: {e}"))?;
    Ok(Some(profile.into_parsed()))
}

pub enum Fail {
    NoData,
    Concat,
    Decode,
}

impl std::fmt::Display for Fail {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Fail::NoData => "empty input file",
            Fail::Concat => "concatenated profiles detected",
            Fail::Decode => "malformed profile format",
        })
    }
}

/// The profile model after postDecode; indexes stand in for Go's pointers.
#[derive(Default, Debug)]
pub struct Profile {
    pub types: Vec<(String, String)>,
    pub samples: Vec<ProfSample>,
    pub mappings: Vec<u64>,
    pub locations: Vec<Location>,
    pub functions: Vec<Function>,
    pub time_nanos: i64,
    pub duration_nanos: i64,
}

#[derive(Default, Debug, Clone)]
pub struct ProfSample {
    /// Indexes into `locations`; None where Go finds no location for the id.
    pub locations: Vec<Option<usize>>,
    pub values: Vec<i64>,
    pub labels: Vec<(String, String)>,
}

#[derive(Default, Debug, Clone)]
pub struct Location {
    pub id: u64,
    /// Indexes into `functions`; None for a line without one.
    pub lines: Vec<Option<usize>>,
}

#[derive(Default, Debug, Clone)]
pub struct Function {
    pub id: u64,
    pub name: String,
}

impl Profile {
    pub fn check_valid(&self) -> Result<(), String> {
        let n = self.types.len();
        if n == 0 && !self.samples.is_empty() {
            return Err("missing sample type information".into());
        }
        for s in &self.samples {
            if s.values.len() != n {
                return Err(format!(
                    "mismatch: sample has {} values vs. {} types",
                    s.values.len(),
                    n
                ));
            }
            if s.locations.iter().any(Option::is_none) {
                return Err("sample has nil location".into());
            }
        }
        let mut seen = std::collections::HashSet::new();
        for &id in &self.mappings {
            if id == 0 {
                return Err("found mapping with reserved ID=0".into());
            }
            if !seen.insert(id) {
                return Err(format!("multiple mappings with same id: {id}"));
            }
        }
        let mut seen = std::collections::HashSet::new();
        for f in &self.functions {
            if f.id == 0 {
                return Err("found function with reserved ID=0".into());
            }
            if !seen.insert(f.id) {
                return Err(format!("multiple functions with same id: {}", f.id));
            }
        }
        let mut seen = std::collections::HashSet::new();
        for l in &self.locations {
            if l.id == 0 {
                return Err("found location with reserved id=0".into());
            }
            if !seen.insert(l.id) {
                return Err(format!("multiple locations with same id: {}", l.id));
            }
            if l.lines.iter().any(Option::is_none) {
                return Err(format!(
                    "location id: {} has a line with nil function",
                    l.id
                ));
            }
        }
        Ok(())
    }

    fn into_parsed(self) -> Parsed {
        let samples = self
            .samples
            .into_iter()
            .map(|s| Sample {
                frames: s
                    .locations
                    .iter()
                    .flatten()
                    .flat_map(|&l| self.locations[l].lines.iter().flatten())
                    .map(|&f| self.functions[f].name.clone())
                    .collect(),
                values: s.values,
                labels: s.labels,
            })
            .collect();
        Parsed {
            types: self.types,
            samples,
            time_nanos: self.time_nanos,
            duration_nanos: self.duration_nanos,
        }
    }
}

struct Field<'a> {
    number: u64,
    wire: u64,
    value: u64,
    data: &'a [u8],
}

fn varint(data: &mut &[u8]) -> Result<u64, Fail> {
    let mut u = 0u64;
    for i in 0..10 {
        let &b = data.get(i).ok_or(Fail::Decode)?;
        u |= u64::from(b & 0x7f) << (7 * i);
        if b & 0x80 == 0 {
            *data = &data[i + 1..];
            return Ok(u);
        }
    }
    Err(Fail::Decode)
}

/// decodeMessage's walk over a message's fields.
fn fields<'a>(
    mut data: &'a [u8],
    mut each: impl FnMut(Field<'a>) -> Result<(), Fail>,
) -> Result<(), Fail> {
    while !data.is_empty() {
        let key = varint(&mut data)?;
        let (wire, mut value, mut body) = (key & 7, 0, &b""[..]);
        match wire {
            0 => value = varint(&mut data)?,
            1 => {
                let b = data.get(..8).ok_or(Fail::Decode)?;
                value = u64::from_le_bytes(b.try_into().unwrap());
                data = &data[8..];
            }
            2 => {
                let n = varint(&mut data)?;
                if n > data.len() as u64 {
                    return Err(Fail::Decode);
                }
                body = &data[..n as usize];
                data = &data[n as usize..];
            }
            5 => {
                let b = data.get(..4).ok_or(Fail::Decode)?;
                value = u64::from(u32::from_le_bytes(b.try_into().unwrap()));
                data = &data[4..];
            }
            _ => return Err(Fail::Decode),
        }
        each(Field {
            number: key >> 3,
            wire,
            value,
            data: body,
        })?;
    }
    Ok(())
}

impl<'a> Field<'a> {
    fn int(&self) -> Result<i64, Fail> {
        if self.wire != 0 {
            return Err(Fail::Decode);
        }
        Ok(self.value as i64)
    }
    fn uint(&self) -> Result<u64, Fail> {
        self.int().map(|v| v as u64)
    }
    fn message(&self) -> Result<&'a [u8], Fail> {
        if self.wire != 2 {
            return Err(Fail::Decode);
        }
        Ok(self.data)
    }
    /// decodeInt64s / decodeUint64s: packed or one value.
    fn ints(&self, out: &mut Vec<u64>) -> Result<(), Fail> {
        if self.wire == 2 {
            let mut data = self.data;
            while !data.is_empty() {
                out.push(varint(&mut data)?);
            }
            return Ok(());
        }
        out.push(self.uint()?);
        Ok(())
    }
}

#[derive(Default)]
struct RawLocation {
    id: u64,
    lines: Vec<u64>,
}

#[derive(Default)]
struct RawFunction {
    id: u64,
    name: i64,
    system: i64,
    file: i64,
}

#[derive(Default)]
struct RawSample {
    locations: Vec<u64>,
    values: Vec<u64>,
    labels: Vec<[i64; 4]>,
}

/// ParseUncompressed: unmarshal and postDecode.
pub fn uncompressed(data: &[u8]) -> Result<Profile, Fail> {
    if data.is_empty() {
        return Err(Fail::NoData);
    }
    let mut types = vec![];
    let mut samples = vec![];
    let mut mappings: Vec<(u64, i64, i64)> = vec![];
    let mut locations = vec![];
    let mut functions = vec![];
    let mut strings: Vec<&[u8]> = vec![];
    let mut comments: Vec<u64> = vec![];
    let mut singles = [0i64; 4];
    let (mut time, mut duration, mut period_type) = (0i64, 0i64, None);
    let pair = |data: &[u8]| -> Result<(i64, i64), Fail> {
        let mut v = (0, 0);
        fields(data, |f| {
            match f.number {
                1 => v.0 = f.int()?,
                2 => v.1 = f.int()?,
                _ => {}
            }
            Ok(())
        })?;
        Ok(v)
    };
    fields(data, |f| {
        match f.number {
            1 => types.push(pair(f.message()?)?),
            2 => {
                let mut s = RawSample::default();
                fields(f.message()?, |f| {
                    match f.number {
                        1 => f.ints(&mut s.locations)?,
                        2 => f.ints(&mut s.values)?,
                        3 => {
                            let mut l = [0i64; 4];
                            fields(f.message()?, |f| {
                                if (1..=4).contains(&f.number) {
                                    l[f.number as usize - 1] = f.int()?;
                                }
                                Ok(())
                            })?;
                            s.labels.push(l)
                        }
                        _ => {}
                    }
                    Ok(())
                })?;
                samples.push(s)
            }
            3 => {
                let mut m = (0, 0, 0);
                fields(f.message()?, |f| {
                    match f.number {
                        1 => m.0 = f.uint()?,
                        2..=4 => {
                            f.uint()?;
                        }
                        5 => m.1 = f.int()?,
                        6 => m.2 = f.int()?,
                        7..=10 => {
                            f.uint()?;
                        }
                        _ => {}
                    }
                    Ok(())
                })?;
                mappings.push(m)
            }
            4 => {
                let mut l = RawLocation::default();
                fields(f.message()?, |f| {
                    match f.number {
                        1 => l.id = f.uint()?,
                        2 | 3 | 5 => {
                            f.uint()?;
                        }
                        4 => {
                            let mut function = 0;
                            fields(f.message()?, |f| {
                                match f.number {
                                    1 => function = f.uint()?,
                                    2 | 3 => {
                                        f.int()?;
                                    }
                                    _ => {}
                                }
                                Ok(())
                            })?;
                            l.lines.push(function)
                        }
                        _ => {}
                    }
                    Ok(())
                })?;
                locations.push(l)
            }
            5 => {
                let mut x = RawFunction::default();
                fields(f.message()?, |f| {
                    match f.number {
                        1 => x.id = f.uint()?,
                        2 => x.name = f.int()?,
                        3 => x.system = f.int()?,
                        4 => x.file = f.int()?,
                        5 => {
                            f.int()?;
                        }
                        _ => {}
                    }
                    Ok(())
                })?;
                functions.push(x)
            }
            6 => {
                strings.push(f.message()?);
                if !strings[0].is_empty() {
                    return Err(Fail::Decode);
                }
            }
            7 | 8 => singles[f.number as usize - 7] = f.int()?,
            14 | 15 => singles[f.number as usize - 12] = f.int()?,
            13 => f.ints(&mut comments)?,
            9 => {
                if time != 0 {
                    return Err(Fail::Concat);
                }
                time = f.int()?
            }
            10 => duration = f.int()?,
            11 => period_type = Some(pair(f.message()?)?),
            12 => {
                f.int()?;
            }
            _ => {}
        }
        Ok(())
    })?;
    let text = |i: i64| -> Result<String, Fail> {
        let s = usize::try_from(i)
            .ok()
            .and_then(|i| strings.get(i))
            .ok_or(Fail::Decode)?;
        Ok(String::from_utf8_lossy(s).into_owned())
    };
    for &(_, file, build) in &mappings {
        text(file)?;
        text(build)?;
    }
    let mut profile = Profile {
        mappings: mappings.iter().map(|m| m.0).collect(),
        time_nanos: time,
        duration_nanos: duration,
        ..Default::default()
    };
    let mut function_index = HashMap::new();
    for (i, f) in functions.iter().enumerate() {
        let name = text(f.name)?;
        text(f.system)?;
        text(f.file)?;
        function_index.insert(f.id, i);
        profile.functions.push(Function { id: f.id, name });
    }
    let mut location_index = HashMap::new();
    for (i, l) in locations.iter().enumerate() {
        location_index.insert(l.id, i);
        profile.locations.push(Location {
            id: l.id,
            lines: l
                .lines
                .iter()
                .map(|&id| {
                    (id != 0)
                        .then(|| function_index.get(&id).copied())
                        .flatten()
                })
                .collect(),
        });
    }
    for (t, u) in types {
        profile.types.push((text(t)?, text(u)?));
    }
    for s in samples {
        let mut labels = vec![];
        for [key, str, _, unit] in s.labels {
            let key = text(key)?;
            if str != 0 {
                labels.push((key, text(str)?));
            } else if unit != 0 {
                text(unit)?;
            }
        }
        profile.samples.push(ProfSample {
            locations: s
                .locations
                .iter()
                .map(|id| location_index.get(id).copied())
                .collect(),
            values: s.values.into_iter().map(|v| v as i64).collect(),
            labels,
        });
    }
    let (pt, pu) = period_type.unwrap_or_default();
    for i in [singles[0], singles[1], pt, pu]
        .into_iter()
        .chain(comments.into_iter().map(|c| c as i64))
        .chain([singles[2], singles[3]])
    {
        text(i)?;
    }
    Ok(profile)
}
