//! Unpacking what others compressed, never beyond a limit.

use std::{
    io::{self, Read},
    mem,
    ops::Deref,
    ptr::NonNull,
    sync::Mutex,
};

use flate2::read::MultiGzDecoder;
use libdeflate_sys::{
    libdeflate_alloc_decompressor, libdeflate_decompressor, libdeflate_free_decompressor,
    libdeflate_gzip_decompress_ex, libdeflate_result_LIBDEFLATE_SUCCESS as SUCCESS,
};

use crate::unwind::Lock;

/// Room for the files after this one, about as many as are unpacked at the same time.
static FREE: Mutex<Vec<Room>> = Mutex::new(Vec::new());
const MAX_FREE: usize = 16;
/// Room for more bytes than this is given back.
const MAX_KEPT: usize = 2 << 20;

/// The content of the gzip file `data`, or nothing when it is larger than `limit`.
pub fn gunzip(data: &[u8], limit: usize) -> io::Result<Option<Unpacked>> {
    // A gzip file ends with the length of its content. It may lie, so only so much is believed of it.
    let length = data.last_chunk().map_or(0, |end| u32::from_le_bytes(*end));
    let likely = (length as usize).min(limit).min(16 * data.len());
    let free = FREE.guard().pop();
    let mut unpacked = Unpacked(free.unwrap_or_default());
    let Room { tool, content } = &mut unpacked.0;
    content.clear();
    if likely == length as usize
        && let Some(tool) = tool.get_or_insert_with(Tool::new)
        && tool.gunzip(data, likely, content)
    {
        return Ok(Some(unpacked));
    }
    MultiGzDecoder::new(data)
        .take(limit as u64 + 1)
        .read_to_end(content)?;
    Ok((content.len() <= limit).then_some(unpacked))
}

/// The content of a file, in room that a later one gets when this is dropped.
pub struct Unpacked(Room);

#[derive(Default)]
struct Room {
    /// None before the first file, and inside that when there was no memory for it.
    tool: Option<Option<Tool>>,
    content: Vec<u8>,
}

impl Deref for Unpacked {
    type Target = [u8];

    fn deref(&self) -> &[u8] {
        &self.0.content
    }
}

impl Drop for Unpacked {
    fn drop(&mut self) {
        let mut free = FREE.guard();
        if self.0.content.capacity() <= MAX_KEPT && free.len() < MAX_FREE {
            free.push(mem::take(&mut self.0));
        }
    }
}

/// libdeflate, which takes two thirds of the time that a reader needs, but only files that are here as a
/// whole.
struct Tool(NonNull<libdeflate_decompressor>);

// SAFETY: it is memory that belongs to nobody else, and no thread is noted in it.
#[expect(unsafe_code)]
unsafe impl Send for Tool {}

#[expect(unsafe_code)]
impl Tool {
    fn new() -> Option<Self> {
        // SAFETY: there is nothing to get wrong. Without memory it is null.
        NonNull::new(unsafe { libdeflate_alloc_decompressor() }).map(Self)
    }

    /// Puts the content of a file into `content`, which is empty. That works for one that has a single
    /// part with `length` bytes in it, which is what nearly everyone sends. With any other it is left
    /// empty, and with broken files as well.
    fn gunzip(&mut self, data: &[u8], length: usize, content: &mut Vec<u8>) -> bool {
        content.reserve(length);
        let (mut read, mut written) = (0, 0);
        // SAFETY: the tool is as it was made, and only used here. It reads and writes no more than the
        // lengths it gets, which are those of the file and at most that of the free room behind the
        // pointers. Both have no other user as long as they are borrowed here.
        let result = unsafe {
            libdeflate_gzip_decompress_ex(
                self.0.as_ptr(),
                data.as_ptr().cast(),
                data.len(),
                content.as_mut_ptr().cast(),
                length,
                &raw mut read,
                &raw mut written,
            )
        };
        let is_whole = result == SUCCESS && read == data.len() && written == length;
        if is_whole {
            // SAFETY: there is room for so many bytes, and they were just written.
            unsafe { content.set_len(length) };
        }
        is_whole
    }
}

#[expect(unsafe_code)]
impl Drop for Tool {
    fn drop(&mut self) {
        // SAFETY: it was made by the function that belongs to this one, and nobody has it any more.
        unsafe { libdeflate_free_decompressor(self.0.as_ptr()) };
    }
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use flate2::{Compression, write::GzEncoder};

    use super::*;

    fn gzip(content: &[u8]) -> Vec<u8> {
        let mut encoder = GzEncoder::new(vec![], Compression::default());
        encoder.write_all(content).unwrap();
        encoder.finish().unwrap()
    }

    #[test]
    fn a_file_of_several_members_is_read_whole() {
        let twice = [gzip(b"one "), gzip(b"two")].concat();
        assert_eq!(*gunzip(&twice, 7).unwrap().unwrap(), *b"one two");
        assert!(gunzip(&twice, 6).unwrap().is_none());
    }

    #[test]
    fn a_plain_file_is_unpacked_at_once() {
        for length in [0, 1, 257, 258, 259, 40_000, 70_000] {
            let content: Vec<u8> = (0..length).map(|at| (at * at % 251) as u8).collect();
            let packed = gzip(&content);
            assert_eq!(*gunzip(&packed, length).unwrap().unwrap(), *content);
            assert!(length == 0 || gunzip(&packed, length - 1).unwrap().is_none());
            let at_once = |file: &[u8], length| {
                let mut unpacked = vec![];
                let is_whole = Tool::new().unwrap().gunzip(file, length, &mut unpacked);
                assert_eq!(unpacked, if is_whole { &content[..] } else { &[] });
                is_whole
            };
            assert!(at_once(&packed, length));
            assert!(!at_once(&packed, length + 1));
            assert!(length == 0 || !at_once(&packed, length - 1));
            // As a reader sees it: the sum of the first part is not where it ends.
            let (body, end) = packed.split_at(packed.len() - 8);
            assert!(!at_once(&[body, b"more", end].concat(), length));
        }
    }

    #[test]
    fn a_damaged_file_is_an_error() {
        let good = gzip(&b"hello ".repeat(50));
        let mut altered = good.clone();
        let checksum = good.len() - 5;
        altered[checksum] ^= 1;
        let trailing = [&good[..], b"0123456789"].concat();
        for bad in [
            &b""[..],
            b"hello world!",
            &good[..good.len() - 3],
            &altered,
            &trailing,
        ] {
            assert!(gunzip(bad, 1000).is_err());
        }
    }
}
