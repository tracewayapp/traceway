//! Unpacking what others compressed, never beyond a limit.

use std::io::{self, Read};

use flate2::read::MultiGzDecoder;

/// The content of the gzip file `data`, or nothing when it is larger than `limit`.
pub fn gunzip(data: &[u8], limit: usize) -> io::Result<Option<Vec<u8>>> {
    // A gzip file ends with the length of its content. It may lie, so only so much is believed of it.
    let length = data.last_chunk().map_or(0, |end| u32::from_le_bytes(*end));
    let likely = (length as usize).min(limit).min(16 * data.len());
    let mut content = Vec::with_capacity(likely + 1);
    MultiGzDecoder::new(data)
        .take(limit as u64 + 1)
        .read_to_end(&mut content)?;
    Ok((content.len() <= limit).then_some(content))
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
