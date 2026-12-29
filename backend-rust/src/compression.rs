//! Unpacking what others compressed, never beyond a limit.

use std::io::{self, Read};

use flate2::{Crc, Decompress, FlushDecompress, Status, read::MultiGzDecoder};

/// The content of the gzip file `data`, or nothing when it is larger than `limit`.
pub fn gunzip(data: &[u8], limit: usize) -> io::Result<Option<Vec<u8>>> {
    // A gzip file ends with the length of its content. It may lie, so only so much is believed of it.
    let length = data.last_chunk().map_or(0, |end| u32::from_le_bytes(*end));
    let likely = (length as usize).min(limit).min(16 * data.len());
    if likely == length as usize
        && let Some(content) = at_once(data, likely)
    {
        return Ok(Some(content));
    }
    let mut content = Vec::with_capacity(likely + 1);
    MultiGzDecoder::new(data)
        .take(limit as u64 + 1)
        .read_to_end(&mut content)?;
    Ok((content.len() <= limit).then_some(content))
}

/// The content of a file that has one part, the plainest header and `length` bytes in it, which is
/// what nearly everyone sends: unpacked into its place, where a reader keeps a window of its own.
/// Anything else is nothing, broken files as well.
fn at_once(data: &[u8], length: usize) -> Option<Vec<u8>> {
    let packed = data.strip_prefix(&[0x1f, 0x8b, 8, 0])?.get(6..)?;
    let (packed, end) = packed.split_last_chunk::<8>()?;
    // The fast loop stops where the longest copy might not fit.
    let mut content = Vec::with_capacity(length + 258);
    let mut stream = Decompress::new(false);
    let status = stream.decompress_vec(packed, &mut content, FlushDecompress::Finish);
    let mut sum = Crc::new();
    sum.update(&content);
    let whole = matches!(status, Ok(Status::StreamEnd))
        && stream.total_in() == packed.len() as u64
        && content.len() == length
        && end[..4] == sum.sum().to_le_bytes();
    whole.then_some(content)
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
        assert_eq!(gunzip(&twice, 7).unwrap().unwrap(), b"one two");
        assert!(gunzip(&twice, 6).unwrap().is_none());
    }

    #[test]
    fn a_plain_file_is_unpacked_at_once() {
        for length in [0, 1, 257, 258, 259, 40_000, 70_000] {
            let content: Vec<u8> = (0..length).map(|at| (at * at % 251) as u8).collect();
            let packed = gzip(&content);
            assert_eq!(at_once(&packed, length).unwrap(), content);
            assert_eq!(gunzip(&packed, length).unwrap().unwrap(), content);
            assert!(at_once(&packed, length + 1).is_none());
            assert!(length == 0 || at_once(&packed, length - 1).is_none());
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
