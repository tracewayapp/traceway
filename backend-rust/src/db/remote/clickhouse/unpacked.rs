//! An answer on its way from the server: an LZ4 frame, unpacked block by block into room that the answers
//! after it use again.

use std::{
    io::{self, BufRead, Cursor, ErrorKind, Read},
    sync::Mutex,
};

use lz4_flex::{block::decompress_into_with_dict, frame::FrameDecoder};

use crate::unwind::Lock;

/// How ClickHouse starts every frame: blocks of at most 256 KB that may repeat what is before them, and
/// no checksums.
const START: [u8; 7] = [0x04, 0x22, 0x4d, 0x18, 0x40, 0x50, 0x77];
const BLOCK: usize = 256 << 10;
/// How far back a block may refer.
const WINDOW: usize = 64 << 10;
/// Before each block is its length, with this bit when it is not compressed.
const IS_PLAIN: u32 = 1 << 31;

/// Room for the answers after this one, about as many as are read at the same time.
static FREE: Mutex<Vec<Room>> = Mutex::new(Vec::new());
const MAX_FREE: usize = 16;

struct Room {
    /// A block as it came.
    packed: Vec<u8>,
    /// What the blocks said, at least as much of it as the next one may refer to.
    text: Vec<u8>,
}

/// The text of a frame.
pub enum Unpacked<R: Read> {
    Usual(Blocks<R>),
    /// Any other frame, which may have all that LZ4 knows of.
    Other(Box<FrameDecoder<Started<R>>>),
}

/// A source of which the first bytes were read.
type Started<R> = io::Chain<Cursor<Vec<u8>>, R>;

pub struct Blocks<R> {
    source: R,
    /// None once everything is unpacked.
    room: Option<Room>,
    /// What of the text is not read yet.
    start: usize,
    end: usize,
}

impl<R: Read> Unpacked<R> {
    pub fn new(mut source: R) -> io::Result<Self> {
        let mut start = Vec::with_capacity(START.len());
        (&mut source)
            .take(START.len() as u64)
            .read_to_end(&mut start)?;
        if start != START {
            let source = Cursor::new(start).chain(source);
            return Ok(Self::Other(FrameDecoder::new(source).into()));
        }
        let free = FREE.guard().pop();
        let room = free.unwrap_or_else(|| Room {
            packed: vec![0; BLOCK],
            text: vec![0; WINDOW + BLOCK],
        });
        Ok(Self::Usual(Blocks {
            source,
            room: Some(room),
            start: 0,
            end: 0,
        }))
    }
}

impl<R: Read> BufRead for Unpacked<R> {
    fn fill_buf(&mut self) -> io::Result<&[u8]> {
        match self {
            Self::Usual(blocks) => blocks.fill_buf(),
            Self::Other(decoder) => {
                if decoder.fill_buf()?.is_empty() {
                    // The frame says where it ends, and its source does so once more.
                    io::copy(decoder.get_mut(), &mut io::sink())?;
                }
                decoder.fill_buf()
            }
        }
    }

    fn consume(&mut self, count: usize) {
        match self {
            Self::Usual(blocks) => blocks.start += count,
            Self::Other(decoder) => decoder.consume(count),
        }
    }
}

impl<R: Read> Read for Unpacked<R> {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        let count = self.fill_buf()?.read(out)?;
        self.consume(count);
        Ok(count)
    }
}

impl<R: Read> Blocks<R> {
    fn fill_buf(&mut self) -> io::Result<&[u8]> {
        while self.start == self.end && self.room.is_some() {
            self.next()?;
        }
        let text = self.room.as_ref().map(|room| &room.text[..]);
        Ok(&text.unwrap_or_default()[self.start..self.end])
    }

    /// Unpacks a block, now that all before it are read.
    fn next(&mut self) -> io::Result<()> {
        let mut length = [0; 4];
        match self.source.read_exact(&mut length) {
            Err(error) if error.kind() == ErrorKind::UnexpectedEof => length = [0; 4],
            read => read?,
        }
        let length = u32::from_le_bytes(length);
        if length == 0 {
            io::copy(&mut self.source, &mut io::sink())?;
            self.leave();
            return Ok(());
        }
        let is_plain = length & IS_PLAIN != 0;
        let length = (length & !IS_PLAIN) as usize;
        if length > BLOCK {
            return Err(invalid("a block of lz4 that is too long"));
        }
        let Some(Room { packed, text }) = &mut self.room else {
            return Ok(());
        };
        if self.end + BLOCK > text.len() {
            text.copy_within(self.end - WINDOW..self.end, 0);
            self.end = WINDOW;
        }
        self.start = self.end;
        let (before, after) = text.split_at_mut(self.end);
        self.end += if is_plain {
            self.source.read_exact(&mut after[..length])?;
            length
        } else {
            let packed = &mut packed[..length];
            self.source.read_exact(packed)?;
            let window = &before[before.len().saturating_sub(WINDOW)..];
            decompress_into_with_dict(packed, &mut after[..BLOCK], window)
                .map_err(|error| invalid(&error.to_string()))?
        };
        Ok(())
    }
}

impl<R> Blocks<R> {
    fn leave(&mut self) {
        (self.start, self.end) = (0, 0);
        if let Some(room) = self.room.take() {
            let mut free = FREE.guard();
            if free.len() < MAX_FREE {
                free.push(room);
            }
        }
    }
}

impl<R> Drop for Blocks<R> {
    fn drop(&mut self) {
        self.leave();
    }
}

fn invalid(what: &str) -> io::Error {
    io::Error::new(ErrorKind::InvalidData, what)
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use lz4_flex::frame::{BlockMode, BlockSize, FrameEncoder, FrameInfo};

    use super::*;

    fn frame(text: &[u8], info: FrameInfo) -> Vec<u8> {
        let mut encoder = FrameEncoder::with_frame_info(info, Vec::new());
        encoder.write_all(text).unwrap();
        // Otherwise it says how long the text is.
        encoder.flush().unwrap();
        encoder.finish().unwrap()
    }

    fn usual() -> FrameInfo {
        FrameInfo::new()
            .block_mode(BlockMode::Linked)
            .block_size(BlockSize::Max256KB)
    }

    /// What repeats itself over any distance, and in between what does not.
    fn text(length: usize) -> Vec<u8> {
        let mut state = 1_u64;
        let mut text = Vec::with_capacity(length + 100);
        while text.len() < length {
            state = state.wrapping_mul(0x5851_f42d_4c95_7f2d).wrapping_add(11);
            let (back, count) = ((state >> 40) as usize % 70_000, (state >> 57) as usize);
            match text.len().checked_sub(back + count) {
                Some(from) if state >> 63 == 0 => text.extend_from_within(from..from + count),
                _ => text.extend(state.to_le_bytes()),
            }
        }
        text.truncate(length);
        text
    }

    fn unpacked(frame: &[u8]) -> io::Result<Vec<u8>> {
        let mut text = Vec::new();
        Unpacked::new(frame)?.read_to_end(&mut text)?;
        Ok(text)
    }

    #[test]
    fn a_frame_of_clickhouse_is_unpacked_like_any_other() {
        for length in [0, 1, 5, WINDOW, BLOCK - 1, BLOCK, BLOCK + 1, 5 * BLOCK + 77] {
            let text = text(length);
            let ours = frame(&text, usual());
            assert_eq!(ours[..START.len()], START);
            assert!(matches!(Unpacked::new(&*ours), Ok(Unpacked::Usual(_))));
            assert!(unpacked(&ours).unwrap() == text, "{length}");
            let other = frame(&text, usual().content_checksum(true));
            assert!(matches!(Unpacked::new(&*other), Ok(Unpacked::Other(_))));
            assert!(unpacked(&other).unwrap() == text, "{length}");
        }
    }

    #[test]
    fn blocks_of_any_length_follow_each_other() {
        // The server ends a block whenever it has something to send.
        let mut encoder = FrameEncoder::with_frame_info(usual(), Vec::new());
        let text = text(3 * BLOCK);
        let mut rest = &text[..];
        for length in (1..).map(|at| at * at * 7) {
            let (now, later) = rest.split_at(rest.len().min(length));
            encoder.write_all(now).unwrap();
            encoder.flush().unwrap();
            rest = later;
            if rest.is_empty() {
                break;
            }
        }
        assert!(unpacked(&encoder.finish().unwrap()).unwrap() == text);
    }

    #[test]
    fn what_is_behind_a_frame_is_read_too() {
        let mut bytes = frame(b"text", usual());
        bytes.extend(b"rest");
        let mut source = &*bytes;
        let mut unpacked = Unpacked::new(&mut source).unwrap();
        let mut text = String::new();
        unpacked.read_to_string(&mut text).unwrap();
        assert!(unpacked.fill_buf().unwrap().is_empty());
        drop(unpacked);
        assert_eq!((&*text, source.len()), ("text", 0));
    }

    #[test]
    fn a_broken_frame_is_an_error() {
        let whole = frame(&text(1000), usual());
        assert!(unpacked(&whole[..whole.len() / 2]).is_err());
        let block = |length: u32| [&START[..], &length.to_le_bytes(), &[0xff; 9]].concat();
        assert!(unpacked(&block(9)).is_err());
        assert!(unpacked(&block(BLOCK as u32 + 1)).is_err());
        // An answer without a body.
        assert!(unpacked(&[]).unwrap().is_empty());
    }
}
