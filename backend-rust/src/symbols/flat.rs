//! The compiled indexes (`.tw`) Go keeps beside each uploaded file, byte for byte: either server
//! reads what the other wrote, so a stack resolves the same whichever one is running.

use std::collections::HashMap;

pub fn u32_at(data: &[u8], at: usize) -> u32 {
    u32::from_le_bytes(data[at..at + 4].try_into().unwrap())
}
pub fn u64_at(data: &[u8], at: usize) -> u64 {
    u64::from_le_bytes(data[at..at + 8].try_into().unwrap())
}

#[derive(Default)]
pub struct Interner {
    list: Vec<Vec<u8>>,
    index: HashMap<Vec<u8>, i32>,
}
impl Interner {
    pub fn intern(&mut self, s: &[u8]) -> i32 {
        if let Some(i) = self.index.get(s) {
            return *i;
        }
        let i = self.list.len() as i32;
        self.list.push(s.to_vec());
        self.index.insert(s.to_vec(), i);
        i
    }
    pub fn get(&self, i: i32) -> &[u8] {
        &self.list[i as usize]
    }
    pub fn len(&self) -> u32 {
        self.list.len() as u32
    }
    /// The end offsets of the strings, then the strings.
    pub fn write(&self, out: &mut Vec<u8>) {
        let mut end = 0u32;
        out.extend(end.to_le_bytes());
        for s in &self.list {
            end = end.wrapping_add(s.len() as u32);
            out.extend(end.to_le_bytes());
        }
        self.list.iter().for_each(|s| out.extend(s));
    }
}

/// A string table inside an index: where it starts and how many strings it has.
#[derive(Clone, Copy)]
pub struct Table {
    at: usize,
    count: usize,
}
impl Table {
    /// The table at `at` and where it ends, unless the data is too short for it.
    pub fn read(data: &[u8], at: u64, count: u32) -> Option<(Table, u64)> {
        let blob = at + (u64::from(count) + 1) * 4;
        if blob > data.len() as u64 {
            return None;
        }
        let at = at as usize;
        let count = count as usize;
        let end = blob + u64::from(u32_at(data, at + count * 4));
        (end <= data.len() as u64).then_some((Table { at, count }, end))
    }
    pub fn get(self, data: &[u8], index: i32) -> Option<String> {
        let index = usize::try_from(index).ok().filter(|i| *i < self.count)?;
        let blob = self.at + (self.count + 1) * 4;
        let offset = |i: usize| blob + u32_at(data, self.at + i * 4) as usize;
        let bytes = data.get(offset(index)..offset(index + 1))?;
        Some(String::from_utf8_lossy(bytes).into_owned())
    }
}

/// The first of `count` records for which `after` holds, as sort.Search finds it.
pub fn search(count: usize, after: impl Fn(usize) -> bool) -> usize {
    let (mut low, mut high) = (0, count);
    while low < high {
        let middle = low + (high - low) / 2;
        if after(middle) {
            high = middle
        } else {
            low = middle + 1
        }
    }
    low
}
