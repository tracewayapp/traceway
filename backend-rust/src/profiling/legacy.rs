//! The formats from before pprof's protobuf. A profile is kept by the names of its functions, and of
//! these formats only those of Java have them. The others hold addresses, which are of no use without
//! the binary: such a profile is accepted and leaves nothing.

use std::collections::HashMap;

use super::parse::{Profile, Sample};

type Parsed = Result<Profile, String>;

/// Reads a profile in one of the formats, or nothing when `data` is in none of them.
pub(super) fn parse(data: &[u8]) -> Option<Parsed> {
    if let Some(profile) = cpu(data) {
        return Some(profile);
    }
    let text = String::from_utf8_lossy(data);
    java(&text).or_else(|| addresses(&text).then(|| Ok(Profile::default())))
}

/// Whether `text` starts like a profile of addresses: a heap, contention, thread or count profile.
fn addresses(text: &str) -> bool {
    let mut lines = text.lines().map(str::trim);
    let first = lines.find(|line| !line.is_empty() && !line.starts_with('#'));
    let first = first.unwrap_or_default();
    let counts = first
        .split_once(" profile: total ")
        .is_some_and(|(kind, total)| {
            !kind.contains(char::is_whitespace) && total.parse::<u64>().is_ok()
        });
    let starts = [
        "heap profile:",
        "--- threadz ",
        "--- Thread ",
        "--- contentionz ",
        "--- contention:",
        "--- mutex:",
    ];
    counts || starts.iter().any(|start| first.starts_with(start))
}

/// The words of a binary profile, whose size and order depend on the machine that wrote it.
struct Words<'a> {
    rest: &'a [u8],
    size: usize,
    big_endian: bool,
}

impl Iterator for Words<'_> {
    type Item = u64;

    fn next(&mut self) -> Option<u64> {
        let (word, rest) = self.rest.split_at_checked(self.size)?;
        self.rest = rest;
        let join = |word, &byte: &u8| word << 8 | u64::from(byte);
        Some(if self.big_endian {
            word.iter().fold(0, join)
        } else {
            word.iter().rev().fold(0, join)
        })
    }
}

/// A binary CPU profile. Java's end with the names of the addresses, as text.
fn cpu(data: &[u8]) -> Option<Parsed> {
    let machines = [(4, false), (4, true), (8, false), (8, true)];
    machines.into_iter().find_map(|(size, big_endian)| {
        let mut words = Words {
            rest: data,
            size,
            big_endian,
        };
        let header: Vec<_> = words.by_ref().take(5).collect();
        match header[..] {
            [0, 3, 0, period, 0] if period > 0 => Some(Ok(Profile::default())),
            [0, 3, 1, period, 0] if period > 0 => Some(java_cpu(words, period)),
            _ => None,
        }
    })
}

/// `period` is the time between two samples, in microseconds.
fn java_cpu(mut words: Words, period: u64) -> Parsed {
    let period = (period as i64).wrapping_mul(1000);
    let mut profile = Java::new([("samples", "count"), ("cpu", "nanoseconds")]);
    while !words.rest.is_empty() {
        let (Some(count), Some(depth)) = (words.next(), words.next()) else {
            return Err("a sample is cut off".into());
        };
        if depth > (words.rest.len() / words.size) as u64 {
            return Err("a sample is cut off".into());
        }
        let stack: Vec<_> = words.by_ref().take(depth as usize).collect();
        if count == 0 && stack == [0] {
            break;
        }
        let count = count as i64;
        profile.add(&stack, [count, count.wrapping_mul(period)]);
    }
    Ok(profile.named(String::from_utf8_lossy(words.rest).lines()))
}

/// A heap or contention profile of Java: attributes, samples, then the names of the addresses.
fn java(text: &str) -> Option<Parsed> {
    let (first, rest) = text.split_once('\n')?;
    let (heap, names) = match first.trim() {
        "--- heapz 1 ---" => (true, ["inuse_objects", "inuse_space"]),
        "--- contentionz 1 ---" => (false, ["contentions", "delay"]),
        _ => return None,
    };
    let lines: Vec<_> = rest
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .collect();
    let mut resolution = None;
    let (mut period, mut since_reset) = (1i64, 0i64);
    let mut at = 0;
    while let Some((attribute, value)) = lines.get(at).and_then(|line| line.split_once('=')) {
        let value = value.trim();
        let number = || {
            let number = value.parse::<i64>();
            number.map_err(|_| format!("{:?} is not a number", lines[at]))
        };
        let read = match attribute.trim() {
            "format" if value == "java" => Ok(()),
            "resolution" => {
                resolution = Some(value);
                Ok(())
            }
            "sampling period" if !heap => number().map(|n| period = n),
            "ms since reset" if !heap => number().map(|n| since_reset = n),
            _ => return None,
        };
        if let Err(e) = read {
            return Some(Err(e));
        }
        at += 1;
    }
    let mut profile = match resolution {
        Some(unit) => Java::new([(names[0], "count"), (names[1], unit)]),
        None => Java::default(),
    };
    profile.0.duration = since_reset.wrapping_mul(1_000_000);
    while let Some(sample) = lines.get(at).and_then(|line| java_sample(line)) {
        let Some((amount, count, stack)) = sample else {
            return Some(Err(format!("malformed sample: {:?}", lines[at])));
        };
        let values = if heap {
            if count == 0 {
                return Some(Err(format!("{:?} is a sample of no objects", lines[at])));
            }
            unsampled(count, amount)
        } else {
            let period = if period == 0 { 1 } else { period };
            [count, amount].map(|n| n.wrapping_mul(period))
        };
        profile.add(&stack, values);
        at += 1;
    }
    Some(Ok(profile.named(lines[at..].iter().copied())))
}

/// `10 20 @ 0xa 0xb`: an amount, a count and a stack. Nothing for a line that is no sample, and
/// nothing in it for one that cannot be read.
fn java_sample(line: &str) -> Option<Option<(i64, i64, Vec<u64>)>> {
    let mut words = line.split_whitespace();
    let (amount, count) = (words.next()?, words.next()?);
    if words.next()? != "@" {
        return None;
    }
    let address = |word: &str| u64::from_str_radix(word.strip_prefix("0x")?, 16).ok();
    let stack: Option<Vec<_>> = words.map(address).collect();
    Some(stack.and_then(|stack| Some((amount.parse().ok()?, count.parse().ok()?, stack))))
}

/// What a heap of which one byte in `RATE` was sampled holds, from the objects and bytes in a sample.
fn unsampled(count: i64, size: i64) -> [i64; 2] {
    const RATE: f64 = 524_288.;
    if count == 0 || size == 0 {
        return [0, 0];
    }
    let average = size as f64 / count as f64;
    let scale = 1. / (1. - (-average / RATE).exp());
    [count, size].map(|n| (n as f64 * scale) as i64)
}

/// A profile whose locations are addresses until their names are read.
#[derive(Default)]
struct Java(Profile, HashMap<u64, usize>);

impl Java {
    fn new(types: [(&str, &str); 2]) -> Self {
        let mut profile = Profile::default();
        for (kind, unit) in types {
            let at = profile.strings.len();
            profile.strings.extend([kind.to_owned(), unit.to_owned()]);
            profile.types.push((at, at + 1));
        }
        Self(profile, HashMap::new())
    }

    fn add(&mut self, stack: &[u64], values: [i64; 2]) {
        let Self(profile, locations) = self;
        let stack = stack.iter().map(|&address| {
            *locations.entry(address).or_insert_with(|| {
                profile.locations.push(Vec::new());
                profile.locations.len() - 1
            })
        });
        let stack = stack.collect();
        profile.samples.push(Sample {
            stack,
            values: values.into(),
            labels: Vec::new(),
        });
    }

    /// Names the addresses, from lines like `0xa com.Foo.bar (Foo.java:3)`.
    fn named<'a>(self, lines: impl Iterator<Item = &'a str>) -> Profile {
        let Self(mut profile, locations) = self;
        for line in lines {
            let Some((address, name)) = line.trim().split_once(char::is_whitespace) else {
                continue;
            };
            let address = address.strip_prefix("0x");
            let address = address.and_then(|hex| u64::from_str_radix(hex, 16).ok());
            let Some(&at) = address.and_then(|address| locations.get(&address)) else {
                continue;
            };
            let name = name.trim();
            let source = name
                .strip_suffix(')')
                .and_then(|name| name.rsplit_once(" ("));
            let name = match source {
                Some((name, _)) => name.trim_end(),
                None if name.contains("generated stub/JIT") => "STUB",
                None => name,
            };
            profile.locations[at] = vec![profile.strings.len()];
            profile.strings.push(name.to_owned());
        }
        profile
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frames(profile: &Profile) -> Vec<&str> {
        profile.frames(&profile.samples[0]).collect()
    }

    #[test]
    fn a_java_heap_has_names() {
        let text = "--- heapz 1 ---\nformat = java\nresolution = bytes\n10 20 @ 0xa 0xb\n\
                    0xa com.Foo.bar (Foo.java:3)\n0xb generated stub/JIT\n";
        let profile = parse(text.as_bytes()).unwrap().unwrap();
        assert_eq!(frames(&profile), ["com.Foo.bar", "STUB"]);
        assert_eq!(profile.samples[0].values, [20_971_530, 10_485_765]);
        let broken = text.replace("20 @", "99999999999999999999 @");
        assert!(parse(broken.as_bytes()).unwrap().is_err());
    }

    #[test]
    fn a_java_cpu_profile_is_binary_until_its_names() {
        let words = [0u32, 3, 1, 10, 0, 2, 1, 0xa, 0, 1, 0];
        let mut data: Vec<_> = words.iter().flat_map(|word| word.to_be_bytes()).collect();
        data.extend(b"0xa com.Main.main (Main.java:9)\n");
        let profile = parse(&data).unwrap().unwrap();
        assert_eq!(frames(&profile), ["com.Main.main"]);
        assert_eq!(profile.samples[0].values, [2, 20_000]);
        assert!(parse(&data[..26]).unwrap().is_err());
    }

    #[test]
    fn a_profile_of_addresses_leaves_nothing() {
        for text in [
            "goroutine profile: total 3\n1 @ 0x1 0x2\n",
            "heap profile: 1: 2 [3: 4] @ heap/1048576\n",
            "--- contentionz 1 ---\ncycles/second = 5\n",
        ] {
            assert!(parse(text.as_bytes()).unwrap().unwrap().samples.is_empty());
        }
        assert!(parse(b"bad").is_none());
    }
}
