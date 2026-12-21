//! Go's compress/gzip reader over compress/flate, for the errors and offsets they report.

const CHUNK_BITS: u32 = 9;
const NUM_CHUNKS: usize = 1 << CHUNK_BITS;
const MAX_NUM_LIT: usize = 286;
const MAX_NUM_DIST: usize = 30;
const WINDOW: usize = 1 << 15;

#[derive(Default, Clone)]
struct Huffman {
    min: u32,
    chunks: Vec<u32>,
    links: Vec<Vec<u32>>,
    link_mask: u32,
}

impl Huffman {
    fn new(lengths: &[u32]) -> Option<Huffman> {
        let mut h = Huffman {
            chunks: vec![0; NUM_CHUNKS],
            ..Default::default()
        };
        let mut count = [0usize; 16];
        let (mut min, mut max) = (0, 0);
        for &n in lengths {
            if n == 0 {
                continue;
            }
            if min == 0 || n < min {
                min = n
            }
            max = max.max(n);
            count[n as usize] += 1;
        }
        if max == 0 {
            return Some(h);
        }
        let mut code = 0usize;
        let mut next = [0usize; 16];
        for i in min..=max {
            code <<= 1;
            next[i as usize] = code;
            code += count[i as usize];
        }
        if code != 1 << max && !(code == 1 && max == 1) {
            return None;
        }
        h.min = min;
        if max > CHUNK_BITS {
            let num_links = 1usize << (max - CHUNK_BITS);
            h.link_mask = num_links as u32 - 1;
            let link = next[CHUNK_BITS as usize + 1] >> 1;
            h.links = vec![vec![]; NUM_CHUNKS - link];
            for j in link..NUM_CHUNKS {
                let reverse = ((j as u16).reverse_bits() >> (16 - CHUNK_BITS)) as usize;
                let off = j - link;
                h.chunks[reverse] = (off << 4) as u32 | (CHUNK_BITS + 1);
                h.links[off] = vec![0; num_links];
            }
        }
        for (i, &n) in lengths.iter().enumerate() {
            if n == 0 {
                continue;
            }
            let code = next[n as usize];
            next[n as usize] += 1;
            let chunk = (i << 4) as u32 | n;
            let reverse = ((code as u16).reverse_bits() >> (16 - n)) as usize;
            if n <= CHUNK_BITS {
                let mut off = reverse;
                while off < NUM_CHUNKS {
                    h.chunks[off] = chunk;
                    off += 1 << n;
                }
            } else {
                let j = reverse & (NUM_CHUNKS - 1);
                let value = (h.chunks[j] >> 4) as usize;
                let table = &mut h.links[value];
                let mut off = reverse >> CHUNK_BITS;
                while off < table.len() {
                    table[off] = chunk;
                    off += 1 << (n - CHUNK_BITS);
                }
            }
        }
        Some(h)
    }

    fn fixed() -> Huffman {
        let mut bits = [8u32; 288];
        bits[144..256].fill(9);
        bits[256..280].fill(7);
        Huffman::new(&bits).unwrap()
    }
}

struct Inflate<'a> {
    limit: usize,
    input: &'a [u8],
    pos: usize,
    start: usize,
    b: u32,
    nb: u32,
    out: Vec<u8>,
}

enum Stop {
    Corrupt(usize),
    Eof,
}

impl Stop {
    fn text(&self) -> String {
        match self {
            Stop::Corrupt(at) => format!("flate: corrupt input before offset {at}"),
            Stop::Eof => "unexpected EOF".into(),
        }
    }
}

impl Inflate<'_> {
    fn offset(&self) -> usize {
        self.pos - self.start
    }
    fn corrupt(&self) -> Stop {
        Stop::Corrupt(self.offset())
    }
    fn byte(&mut self) -> Result<u8, Stop> {
        let &c = self.input.get(self.pos).ok_or(Stop::Eof)?;
        self.pos += 1;
        Ok(c)
    }
    fn more(&mut self) -> Result<(), Stop> {
        let c = self.byte()?;
        self.b |= u32::from(c).checked_shl(self.nb).unwrap_or(0);
        self.nb += 8;
        Ok(())
    }
    fn need(&mut self, n: u32) -> Result<(), Stop> {
        while self.nb < n {
            self.more()?;
        }
        Ok(())
    }
    fn take(&mut self, n: u32) -> u32 {
        let v = self.b & ((1u32 << n) - 1);
        self.b >>= n;
        self.nb -= n;
        v
    }
    fn sym(&mut self, h: &Huffman) -> Result<usize, Stop> {
        let mut n = h.min;
        loop {
            while self.nb < n {
                let c = self.byte()?;
                self.b |= u32::from(c) << (self.nb & 31);
                self.nb += 8;
            }
            let mut chunk = h.chunks[self.b as usize & (NUM_CHUNKS - 1)];
            n = chunk & 15;
            if n > CHUNK_BITS {
                chunk =
                    h.links[(chunk >> 4) as usize][((self.b >> CHUNK_BITS) & h.link_mask) as usize];
                n = chunk & 15;
            }
            if n <= self.nb {
                if n == 0 {
                    return Err(self.corrupt());
                }
                self.b >>= n & 31;
                self.nb -= n;
                return Ok((chunk >> 4) as usize);
            }
        }
    }

    fn dynamic(&mut self) -> Result<(Huffman, Huffman), Stop> {
        const ORDER: [usize; 19] = [
            16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
        ];
        self.need(14)?;
        let nlit = self.take(5) as usize + 257;
        if nlit > MAX_NUM_LIT {
            return Err(self.corrupt());
        }
        let ndist = self.take(5) as usize + 1;
        if ndist > MAX_NUM_DIST {
            return Err(self.corrupt());
        }
        let nclen = self.take(4) as usize + 4;
        let mut codebits = [0u32; 19];
        for &o in &ORDER[..nclen] {
            self.need(3)?;
            codebits[o] = self.take(3);
        }
        let h = Huffman::new(&codebits).ok_or_else(|| self.corrupt())?;
        let n = nlit + ndist;
        let mut bits = vec![0u32; n];
        let mut i = 0;
        while i < n {
            let x = self.sym(&h)?;
            if x < 16 {
                bits[i] = x as u32;
                i += 1;
                continue;
            }
            let (mut rep, nb, b) = match x {
                16 => {
                    if i == 0 {
                        return Err(self.corrupt());
                    }
                    (3, 2, bits[i - 1])
                }
                17 => (3, 3, 0),
                _ => (11, 7, 0),
            };
            self.need(nb)?;
            rep += self.take(nb) as usize;
            if i + rep > n {
                return Err(self.corrupt());
            }
            bits[i..i + rep].fill(b);
            i += rep;
        }
        let (Some(mut lit), Some(dist)) =
            (Huffman::new(&bits[..nlit]), Huffman::new(&bits[nlit..]))
        else {
            return Err(self.corrupt());
        };
        lit.min = lit.min.max(bits[256]);
        Ok((lit, dist))
    }

    fn block(&mut self, lit: &Huffman, dist: Option<&Huffman>, base: usize) -> Result<(), Stop> {
        loop {
            let v = self.sym(lit)?;
            let (mut length, n) = match v {
                0..=255 => {
                    self.out.push(v as u8);
                    if self.out.len() > self.limit {
                        return Ok(());
                    }
                    continue;
                }
                256 => return Ok(()),
                257..=264 => (v - 254, 0),
                265..=268 => (v * 2 - 519, 1),
                269..=272 => (v * 4 - 1057, 2),
                273..=276 => (v * 8 - 2149, 3),
                277..=280 => (v * 16 - 4365, 4),
                281..=284 => (v * 32 - 8861, 5),
                285 => (258, 0),
                _ => return Err(self.corrupt()),
            };
            if n > 0 {
                self.need(n)?;
                length += self.take(n) as usize;
            }
            let mut d = match dist {
                None => {
                    self.need(5)?;
                    let d = ((self.b & 0x1f) as u8) << 3;
                    self.take(5);
                    d.reverse_bits() as usize
                }
                Some(h) => self.sym(h)?,
            };
            match d {
                0..=3 => d += 1,
                4..=29 => {
                    let nb = (d as u32 - 2) >> 1;
                    let mut extra = (d & 1) << nb;
                    self.need(nb)?;
                    extra |= self.take(nb) as usize;
                    d = (1 << (nb + 1)) + 1 + extra;
                }
                _ => return Err(self.corrupt()),
            }
            if d > (self.out.len() - base).min(WINDOW) {
                return Err(self.corrupt());
            }
            for _ in 0..length {
                let c = self.out[self.out.len() - d];
                self.out.push(c);
            }
            if self.out.len() > self.limit {
                return Ok(());
            }
        }
    }

    /// One DEFLATE stream; the input position stops right after its last block.
    fn stream(&mut self, limit: usize) -> Result<(), Stop> {
        let base = self.out.len();
        let fixed = Huffman::fixed();
        loop {
            self.need(3)?;
            let last = self.take(1) == 1;
            match self.take(2) {
                0 => {
                    self.nb = 0;
                    self.b = 0;
                    let mut head = [0u8; 4];
                    for byte in &mut head {
                        *byte = self.byte()?;
                    }
                    let n = u16::from_le_bytes([head[0], head[1]]);
                    if u16::from_le_bytes([head[2], head[3]]) != !n {
                        return Err(self.corrupt());
                    }
                    for _ in 0..n {
                        let c = self.byte()?;
                        self.out.push(c);
                        if self.out.len() > self.limit {
                            return Ok(());
                        }
                    }
                }
                1 => self.block(&fixed, None, base)?,
                2 => {
                    let (lit, dist) = self.dynamic()?;
                    self.block(&lit, Some(&dist), base)?;
                }
                _ => return Err(self.corrupt()),
            }
            if last || self.out.len() > limit {
                return Ok(());
            }
        }
    }
}

fn crc32(data: &[u8], mut crc: u32) -> u32 {
    crc = !crc;
    for &b in data {
        crc ^= u32::from(b);
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xedb8_8320
            } else {
                crc >> 1
            };
        }
    }
    !crc
}

const HEADER: &str = "gzip: invalid header";

/// readHeader; Ok(false) when the input ended cleanly before another member.
fn header(input: &[u8], pos: &mut usize) -> Result<bool, String> {
    if *pos == input.len() {
        return Ok(false);
    }
    let eof = || "unexpected EOF".to_string();
    let fixed = input.get(*pos..*pos + 10).ok_or_else(eof)?;
    if fixed[0] != 0x1f || fixed[1] != 0x8b || fixed[2] != 8 {
        return Err(HEADER.into());
    }
    let flags = fixed[3];
    let begin = *pos;
    *pos += 10;
    if flags & 4 != 0 {
        let len = input.get(*pos..*pos + 2).ok_or_else(eof)?;
        let len = u16::from_le_bytes([len[0], len[1]]) as usize;
        *pos += 2;
        input.get(*pos..*pos + len).ok_or_else(eof)?;
        *pos += len;
    }
    for flag in [8, 16] {
        if flags & flag != 0 {
            let rest = &input[*pos..];
            match rest.iter().take(512).position(|&c| c == 0) {
                Some(i) => *pos += i + 1,
                None if rest.len() < 512 => return Err(eof()),
                None => return Err(HEADER.into()),
            }
        }
    }
    if flags & 2 != 0 {
        let sum = input.get(*pos..*pos + 2).ok_or_else(eof)?;
        if u16::from_le_bytes([sum[0], sum[1]]) != crc32(&input[begin..*pos], 0) as u16 {
            return Err(HEADER.into());
        }
        *pos += 2;
    }
    Ok(true)
}

/// io.ReadAll(gzip.NewReader(data)): every member, or the error Go stops on, flagged when
/// gzip.NewReader itself returns it. Ok(None) once the output passes `limit`.
pub fn read_all(input: &[u8], limit: usize) -> Result<Option<Vec<u8>>, (bool, String)> {
    let mut pos = 0;
    match header(input, &mut pos) {
        Ok(true) => {}
        Ok(false) => return Err((true, "EOF".into())),
        Err(e) => return Err((true, e)),
    }
    members(input, pos, limit).map_err(|e| (false, e))
}

fn members(input: &[u8], mut pos: usize, limit: usize) -> Result<Option<Vec<u8>>, String> {
    let mut out = vec![];
    loop {
        let start = out.len();
        let mut inflate = Inflate {
            limit,
            input,
            pos,
            start: pos,
            b: 0,
            nb: 0,
            out,
        };
        let result = inflate.stream(limit);
        out = inflate.out;
        if out.len() > limit {
            return Ok(None);
        }
        pos = inflate.pos;
        result.map_err(|e| e.text())?;
        let trailer = input.get(pos..pos + 8).ok_or("unexpected EOF")?;
        let crc = u32::from_le_bytes(trailer[..4].try_into().unwrap());
        let size = u32::from_le_bytes(trailer[4..].try_into().unwrap());
        if crc != crc32(&out[start..], 0) || size != (out.len() - start) as u32 {
            return Err("gzip: invalid checksum".into());
        }
        pos += 8;
        if !header(input, &mut pos)? {
            return Ok(Some(out));
        }
    }
}

fn adler32(data: &[u8]) -> u32 {
    let (mut a, mut b) = (1u32, 0u32);
    for &c in data {
        a = (a + u32::from(c)) % 65521;
        b = (b + a) % 65521;
    }
    b << 16 | a
}

/// The first `want` bytes a compress/zlib reader yields from `input`, and the error it stops on
/// before that many, if any.
pub fn zlib(input: &[u8], want: u64) -> (Vec<u8>, Option<String>) {
    let fail = |e: &str| (vec![], Some(e.to_string()));
    let Some(head) = input.get(..2) else {
        return fail("unexpected EOF");
    };
    if head[0] & 0x0f != 8 || head[0] >> 4 > 7 || u16::from_be_bytes([head[0], head[1]]) % 31 != 0 {
        return fail("zlib: invalid header");
    }
    let mut pos = 2;
    if head[1] & 0x20 != 0 {
        let Some(sum) = input.get(2..6) else {
            return fail("unexpected EOF");
        };
        if u32::from_be_bytes(sum.try_into().unwrap()) != 1 {
            return fail("zlib: invalid dictionary");
        }
        pos = 6;
    }
    let limit = usize::try_from(want)
        .unwrap_or(usize::MAX)
        .saturating_sub(1);
    let mut inflate = Inflate {
        limit,
        input,
        pos,
        start: pos,
        b: 0,
        nb: 0,
        out: vec![],
    };
    let result = inflate.stream(limit);
    let (out, pos) = (inflate.out, inflate.pos);
    if out.len() as u64 >= want {
        return (out, None);
    }
    if let Err(e) = result {
        return (out, Some(e.text()));
    }
    let error = match input.get(pos..pos + 4) {
        None => Some("unexpected EOF".into()),
        Some(sum) if u32::from_be_bytes(sum.try_into().unwrap()) != adler32(&out) => {
            Some("zlib: invalid checksum".into())
        }
        _ => None,
    };
    (out, error)
}

#[cfg(test)]
mod tests {
    use super::read_all;
    use std::io::Write;

    #[test]
    fn matches_go_gzip() {
        let mut z = flate2::write::GzEncoder::new(vec![], flate2::Compression::default());
        z.write_all(&b"hello hello hello world ".repeat(400))
            .unwrap();
        let good = z.finish().unwrap();
        assert_eq!(
            read_all(&good, usize::MAX).unwrap().unwrap(),
            b"hello hello hello world ".repeat(400)
        );
        let twice = [good.clone(), good.clone()].concat();
        assert_eq!(
            read_all(&twice, usize::MAX).unwrap().unwrap().len(),
            2 * 24 * 400
        );
        assert_eq!(
            read_all(&good[..5], usize::MAX).unwrap_err().1,
            "unexpected EOF"
        );
        assert_eq!(
            read_all(&[good.clone(), b"x".to_vec()].concat(), usize::MAX)
                .unwrap_err()
                .1,
            "unexpected EOF"
        );
        assert_eq!(
            read_all(&[good.clone(), b"xxxxxxxxxx".to_vec()].concat(), usize::MAX)
                .unwrap_err()
                .1,
            "gzip: invalid header"
        );
        let mut bad = good.clone();
        let n = bad.len();
        bad[n - 5] ^= 1;
        assert_eq!(
            read_all(&bad, usize::MAX).unwrap_err().1,
            "gzip: invalid checksum"
        );
        assert_eq!(
            read_all(&good[..good.len() - 3], usize::MAX).unwrap_err().1,
            "unexpected EOF"
        );
        let mut stored = vec![0x1f, 0x8b, 8, 0, 0, 0, 0, 0, 0, 0xff, 1, 3, 0, 0, 0];
        assert_eq!(
            read_all(&stored, usize::MAX).unwrap_err().1,
            "flate: corrupt input before offset 5"
        );
        stored[11..15].copy_from_slice(&[1, 0, 0xfe, 0xff]);
        assert_eq!(
            read_all(&stored, usize::MAX).unwrap_err().1,
            "unexpected EOF"
        );
        assert_eq!(
            read_all(&[0x1f, 0x8b, 8, 0, 0, 0, 0, 0, 0, 0xff, 0xff], usize::MAX)
                .unwrap_err()
                .1,
            "flate: corrupt input before offset 1"
        );
    }
}
