//! Rows on their way to the server: an LZ4 frame, whose blocks can be unpacked on their own. So every
//! upload packs its rows itself, and what is sent together is one behind the other.

use std::{mem, ops::Range, sync::Mutex};

use lz4_flex::block::{CompressTable, compress_into_with_table, get_maximum_output_size};

use crate::unwind::Lock;

/// A frame of independent blocks, each of at most 64 KB, without checksums. The last byte is one of the
/// two before it.
const START: [u8; 7] = [0x04, 0x22, 0x4d, 0x18, 0x60, 0x40, 0x82];
const END: [u8; 4] = [0; 4];
const BLOCK: usize = 64 << 10;
/// Before each block is its length, with this bit when it is not compressed.
const LENGTH: usize = 4;
const IS_PLAIN: u32 = 1 << 31;
/// The server has more work with less than this when it is packed.
const PACKED_FROM: usize = 4 << 10;

/// Tables for the uploads after this one, about as many as can be packed at the same time.
static FREE: Mutex<Vec<Table>> = Mutex::new(Vec::new());
const MAX_FREE: usize = 16;
/// Where the blocks of large uploads were, for those of the next ones. New memory of such a size comes
/// from the system, page by page.
static FREE_BYTES: Mutex<Vec<Vec<u8>>> = Mutex::new(Vec::new());
const LARGE: Range<usize> = 64 << 10..4 << 20;

/// Some blocks of a frame.
pub struct Blocks {
    bytes: Vec<u8>,
    /// There is only one, which is not compressed.
    is_plain: bool,
}

impl Drop for Blocks {
    fn drop(&mut self) {
        if LARGE.contains(&self.bytes.capacity()) {
            let mut free = FREE_BYTES.guard();
            if free.len() < MAX_FREE {
                self.bytes.clear();
                free.push(mem::take(&mut self.bytes));
            }
        }
    }
}

/// What makes [`Blocks`] of all that is added to it.
pub struct Packer {
    table: Table,
    packed: Vec<u8>,
}

/// What packing takes place on. Each part is as large as a block.
struct Table {
    /// What does not fill a block yet.
    rest: Vec<u8>,
    room: Vec<u8>,
    /// Where the compression has seen what, in a block that is full and in one that is not.
    full: CompressTable,
    partial: CompressTable,
}

impl Packer {
    pub fn new() -> Self {
        let free = FREE.guard().pop();
        Self {
            table: free.unwrap_or_else(|| Table {
                rest: Vec::with_capacity(BLOCK),
                room: vec![0; get_maximum_output_size(BLOCK)],
                full: CompressTable::large(),
                partial: CompressTable::small(),
            }),
            packed: vec![],
        }
    }

    pub fn add(&mut self, mut bytes: &[u8]) {
        while self.table.rest.len() + bytes.len() > BLOCK {
            let (now, later) = bytes.split_at(BLOCK - self.table.rest.len());
            if self.table.rest.is_empty() {
                self.pack(now);
            } else {
                self.table.rest.extend_from_slice(now);
                self.pack_rest();
            }
            bytes = later;
        }
        self.table.rest.extend_from_slice(bytes);
    }

    pub fn finish(mut self) -> Blocks {
        let is_plain = self.packed.is_empty() && self.table.rest.len() <= PACKED_FROM;
        // Without a single byte there is no block: it would look like the end.
        if !self.table.rest.is_empty() {
            if is_plain {
                keep(&mut self.packed, &self.table.rest);
                self.table.rest.clear();
            } else {
                self.pack_rest();
            }
        }
        let mut free = FREE.guard();
        if free.len() < MAX_FREE {
            free.push(self.table);
        }
        Blocks {
            bytes: self.packed,
            is_plain,
        }
    }

    fn pack_rest(&mut self) {
        let mut rest = mem::take(&mut self.table.rest);
        self.pack(&rest);
        rest.clear();
        self.table.rest = rest;
    }

    fn pack(&mut self, block: &[u8]) {
        let Table {
            room,
            full,
            partial,
            ..
        } = &mut self.table;
        let seen = if block.len() == BLOCK { full } else { partial };
        if self.packed.capacity() == 0 && block.len() == BLOCK {
            self.packed = FREE_BYTES.guard().pop().unwrap_or_default();
        }
        match compress_into_with_table(block, room, seen) {
            Ok(length) if length < block.len() => {
                self.packed.reserve(LENGTH + length);
                self.packed.extend((length as u32).to_le_bytes());
                self.packed.extend_from_slice(&room[..length]);
            }
            _ => keep(&mut self.packed, block),
        }
    }
}

/// Adds a block as it is.
fn keep(packed: &mut Vec<u8>, block: &[u8]) {
    packed.reserve(LENGTH + block.len());
    packed.extend((block.len() as u32 | IS_PLAIN).to_le_bytes());
    packed.extend_from_slice(block);
}

/// The body of a request with all of these, and whether it is packed.
pub fn body<'a>(all: &[&'a Blocks]) -> (Vec<&'a [u8]>, bool) {
    let size: usize = all.iter().map(|blocks| blocks.bytes.len()).sum();
    let is_plain = all.iter().all(|blocks| blocks.is_plain) && size <= PACKED_FROM;
    let blocks = all.iter().map(|blocks| &blocks.bytes[..]);
    let body = if is_plain {
        let plain = blocks.map(|bytes| bytes.get(LENGTH..).unwrap_or_default());
        plain.collect()
    } else {
        [&START[..]]
            .into_iter()
            .chain(blocks)
            .chain([&END[..]])
            .collect()
    };
    (body, !is_plain)
}

#[cfg(test)]
mod tests {
    use std::io::Read;

    use lz4_flex::frame::FrameDecoder;

    use super::*;

    impl Blocks {
        /// What the server makes of them.
        pub fn unpacked(&self) -> Vec<u8> {
            unpacked(&[self])
        }
    }

    fn unpacked(all: &[&Blocks]) -> Vec<u8> {
        let (body, is_packed) = body(all);
        let body = body.concat();
        if !is_packed {
            return body;
        }
        let mut bytes = Vec::new();
        FrameDecoder::new(&*body).read_to_end(&mut bytes).unwrap();
        bytes
    }

    #[test]
    fn what_is_packed_apart_is_unpacked_together() {
        let text = |length: usize| -> Vec<u8> {
            let words = (0..).flat_map(|at: usize| format!("{} ", at * at % 997).into_bytes());
            words.take(length).collect()
        };
        let noise = |length: usize| -> Vec<u8> {
            let mut state = 1_u64;
            let bytes = (0..length).map(|_| {
                state = state.wrapping_mul(0x5851_f42d_4c95_7f2d).wrapping_add(11);
                (state >> 56) as u8
            });
            bytes.collect()
        };
        let mut all = Vec::new();
        let mut expected = Vec::new();
        for length in [0, 1, 4096, 4097, BLOCK - 1, BLOCK, BLOCK + 1, 3 * BLOCK + 5] {
            for part in [1, 1000, BLOCK, 5 * BLOCK] {
                for bytes in [text(length), noise(length)] {
                    let mut packer = Packer::new();
                    bytes.chunks(part).for_each(|part| packer.add(part));
                    let blocks = packer.finish();
                    assert!(blocks.unpacked() == bytes, "{length} in parts of {part}");
                    assert_eq!(blocks.is_plain, length <= PACKED_FROM);
                    expected.extend(bytes);
                    all.push(blocks);
                }
            }
        }
        assert!(unpacked(&all.iter().collect::<Vec<_>>()) == expected);
    }

    #[test]
    fn a_little_is_sent_as_it_is() {
        let blocks = |length| {
            let mut packer = Packer::new();
            packer.add(&vec![b'a'; length]);
            packer.finish()
        };
        let (few, many) = (blocks(100), blocks(4000));
        assert_eq!(body(&[&few]), (vec![&[b'a'; 100][..]], false));
        assert!(!body(&[&few, &few]).1);
        assert!(body(&[&many, &few]).1);
    }
}
