//! debug/dwarf's New and AddTypes: the unit and abbreviation parsing that can refuse a file.

use std::collections::HashMap;

/// debug/dwarf's buf; offsets are its 32-bit Offset.
struct Buf<'a> {
    name: String,
    off: u32,
    data: &'a [u8],
    big: bool,
    err: Option<String>,
}

impl<'a> Buf<'a> {
    fn new(name: &str, data: &'a [u8], big: bool) -> Self {
        Buf {
            name: name.into(),
            off: 0,
            data,
            big,
            err: None,
        }
    }
    fn error(&mut self, s: &str) {
        if self.err.is_none() {
            self.data = &[];
            self.err = Some(format!(
                "decoding dwarf section {} at offset {:#x}: {s}",
                self.name, self.off
            ));
        }
    }
    fn bytes(&mut self, n: i64) -> Option<&'a [u8]> {
        if n < 0 || (self.data.len() as i64) < n {
            self.error("underflow");
            return None;
        }
        let (head, rest) = self.data.split_at(n as usize);
        self.data = rest;
        self.off = self.off.wrapping_add(n as u32);
        Some(head)
    }
    fn uint8(&mut self) -> u8 {
        self.bytes(1).map_or(0, |b| b[0])
    }
    fn uint16(&mut self) -> u16 {
        let big = self.big;
        self.bytes(2).map_or(0, |b| {
            if big {
                u16::from_be_bytes([b[0], b[1]])
            } else {
                u16::from_le_bytes([b[0], b[1]])
            }
        })
    }
    fn uint32(&mut self) -> u32 {
        let big = self.big;
        self.bytes(4).map_or(0, |b| {
            let a = b.try_into().unwrap();
            if big {
                u32::from_be_bytes(a)
            } else {
                u32::from_le_bytes(a)
            }
        })
    }
    fn uint64(&mut self) -> u64 {
        let big = self.big;
        self.bytes(8).map_or(0, |b| {
            let a = b.try_into().unwrap();
            if big {
                u64::from_be_bytes(a)
            } else {
                u64::from_le_bytes(a)
            }
        })
    }
    fn varint(&mut self) -> (u64, u32) {
        let mut c = 0u64;
        let mut bits = 0u32;
        for (i, &byte) in self.data.iter().enumerate() {
            c |= u64::from(byte & 0x7f).checked_shl(bits).unwrap_or(0);
            bits += 7;
            if byte & 0x80 == 0 {
                self.off = self.off.wrapping_add(i as u32 + 1);
                self.data = &self.data[i + 1..];
                return (c, bits);
            }
        }
        (0, 0)
    }
    fn uint(&mut self) -> u64 {
        let (x, bits) = self.varint();
        if bits == 0 {
            self.error("underflow");
        }
        x
    }
    fn int(&mut self) {
        let (_, bits) = self.varint();
        if bits == 0 {
            self.error("underflow");
        }
    }
    fn unit_length(&mut self) -> (u32, bool) {
        let length = self.uint32();
        if length == 0xffff_ffff {
            return (self.uint64() as u32, true);
        }
        if length >= 0xffff_fff0 {
            self.error("unit length has reserved value");
        }
        (length, false)
    }
}

pub struct Dwarf<'a> {
    abbrev: &'a [u8],
    big: bool,
    parsed: HashMap<u64, ()>,
}

const IMPLICIT_CONST: u32 = 0x21;

fn known_form(form: u32) -> bool {
    matches!(form, 0x01 | 0x03..=0x2c | 0x1f20 | 0x1f21)
}

impl<'a> Dwarf<'a> {
    pub fn new(abbrev: &'a [u8], info: &[u8]) -> Result<Dwarf<'a>, String> {
        let short = |n: usize| format!("decoding dwarf section info at offset {n:#x}: too short");
        if info.len() < 6 {
            return Err(short(info.len()));
        }
        let mut offset = 4;
        if info[..4] == [0xff; 4] {
            if info.len() < 14 {
                return Err(short(info.len()));
            }
            offset = 12;
        }
        let big = match (info[offset], info[offset + 1]) {
            (0, 0) => {
                return Err(
                    "decoding dwarf section info at offset 0x4: unsupported version 0".into(),
                );
            }
            (0, _) => true,
            (_, 0) => false,
            _ => {
                return Err(
                    "decoding dwarf section info at offset 0x4: cannot determine byte order".into(),
                );
            }
        };
        let mut d = Dwarf {
            abbrev,
            big,
            parsed: HashMap::new(),
        };
        d.units(info)?;
        Ok(d)
    }

    fn units(&mut self, info: &[u8]) -> Result<(), String> {
        let mut b = Buf::new("info", info, self.big);
        let mut count = 0;
        while !b.data.is_empty() {
            let (len, _) = b.unit_length();
            b.bytes(i64::from(len));
            if len > 0 {
                count += 1;
            }
        }
        if let Some(e) = b.err {
            return Err(e);
        }
        let mut b = Buf::new("info", info, self.big);
        for _ in 0..count {
            if let Some(e) = &b.err {
                return Err(e.clone());
            }
            let (mut n, mut is64) = (0, false);
            while n == 0 {
                (n, is64) = b.unit_length();
            }
            let data_off = b.off;
            let version = b.uint16();
            if !(2..=5).contains(&version) {
                b.error(&format!("unsupported DWARF version {version}"));
                break;
            }
            let mut utype = 0;
            if version >= 5 {
                utype = b.uint8();
                b.uint8();
            }
            let abbrev = if is64 { b.uint64() } else { b.uint32().into() };
            if let Err(e) = self.abbrev_table(abbrev) {
                if b.err.is_none() {
                    b.err = Some(e);
                }
                break;
            }
            if version < 5 {
                b.uint8();
            }
            match utype {
                4 | 5 => {
                    b.uint64();
                }
                2 | 6 => {
                    b.uint64();
                    if is64 {
                        b.uint64();
                    } else {
                        b.uint32();
                    }
                }
                _ => {}
            }
            let used = b.off.wrapping_sub(data_off);
            b.bytes(i64::from(n.wrapping_sub(used)));
        }
        b.err.map_or(Ok(()), Err)
    }

    fn abbrev_table(&mut self, off: u64) -> Result<(), String> {
        if self.parsed.contains_key(&off) {
            return Ok(());
        }
        let data = if off > self.abbrev.len() as u64 {
            &[][..]
        } else {
            &self.abbrev[off as usize..]
        };
        let mut b = Buf::new("abbrev", data, self.big);
        loop {
            let id = b.uint() as u32;
            if id == 0 {
                break;
            }
            let mut b1 = Buf {
                name: b.name.clone(),
                off: b.off,
                data: b.data,
                big: b.big,
                err: b.err.clone(),
            };
            b1.uint();
            b1.uint8();
            let mut n = 0usize;
            loop {
                let tag = b1.uint();
                let form = b1.uint();
                if tag == 0 && form == 0 {
                    break;
                }
                if form as u32 == IMPLICIT_CONST {
                    b1.int();
                }
                n += 1;
            }
            if let Some(e) = b1.err {
                return Err(e);
            }
            b.uint();
            b.uint8();
            for _ in 0..n {
                b.uint();
                let form = b.uint() as u32;
                if !known_form(form) {
                    b.error("cannot determine class of unknown attribute form");
                }
                if form == IMPLICIT_CONST {
                    b.int();
                }
            }
            b.uint();
            b.uint();
        }
        if let Some(e) = b.err {
            return Err(e);
        }
        self.parsed.insert(off, ());
        Ok(())
    }

    pub fn types(&mut self, name: &str, types: &[u8]) -> Result<(), String> {
        let mut b = Buf::new(name, types, self.big);
        while !b.data.is_empty() {
            let (n, is64) = b.unit_length();
            let hdr = b.off;
            let version = b.uint16();
            if version != 4 {
                b.error(&format!("unsupported DWARF version {version}"));
                return Err(b.err.unwrap());
            }
            let abbrev = if is64 { b.uint64() } else { b.uint32().into() };
            self.abbrev_table(abbrev)?;
            b.uint8();
            b.uint64();
            if is64 {
                let to = b.uint64();
                if to != u64::from(to as u32) {
                    b.error("type unit type offset overflow");
                    return Err(b.err.unwrap());
                }
            } else {
                b.uint32();
            }
            let used = b.off.wrapping_sub(hdr);
            b.bytes(i64::from(n.wrapping_sub(used)));
            if let Some(e) = b.err {
                return Err(e);
            }
        }
        Ok(())
    }
}
