//! An upload body: a small one stays in memory, a larger one goes to a temporary file that is
//! read through a mapping.
#![expect(unsafe_code)]

use std::{
    fs::File,
    io::{self, Write},
    ops::Deref,
    os::fd::AsRawFd,
};

const MEMORY: usize = 8 << 20;

#[derive(Default)]
pub struct Spool {
    buffer: Vec<u8>,
    file: Option<File>,
    written: usize,
}
impl Spool {
    pub fn len(&self) -> usize {
        self.written + self.buffer.len()
    }
    pub fn extend(&mut self, data: &[u8]) {
        self.buffer.extend_from_slice(data)
    }
    /// Whether enough is waiting in memory for `flush` to be worth a trip to the disk.
    pub fn full(&self) -> bool {
        self.buffer.len() > if self.file.is_some() { 1 << 20 } else { MEMORY }
    }
    pub fn flush(&mut self) -> io::Result<()> {
        let file = match &mut self.file {
            Some(file) => file,
            file => file.insert(tempfile::tempfile()?),
        };
        file.write_all(&self.buffer)?;
        self.written += self.buffer.len();
        self.buffer = vec![];
        Ok(())
    }
    pub fn finish(mut self) -> io::Result<Body> {
        if self.file.is_some() {
            self.flush()?;
        }
        match self.file {
            Some(file) => Mapped::new(&file, self.written).map(Body::Mapped),
            None => Ok(Body::Memory(self.buffer)),
        }
    }
}

pub enum Body {
    Memory(Vec<u8>),
    Mapped(Mapped),
}
impl Deref for Body {
    type Target = [u8];
    fn deref(&self) -> &[u8] {
        match self {
            Self::Memory(data) => data,
            Self::Mapped(map) => map,
        }
    }
}

pub struct Mapped {
    at: *mut libc::c_void,
    len: usize,
}
// SAFETY: the mapping is read-only and lives until the drop.
unsafe impl Send for Mapped {}
// SAFETY: as above, and nobody writes to it.
unsafe impl Sync for Mapped {}
impl Mapped {
    fn new(file: &File, len: usize) -> io::Result<Self> {
        // SAFETY: a fresh private mapping of a nonempty file. It has no name, so nothing else
        // can change or shorten it.
        let at = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                len,
                libc::PROT_READ,
                libc::MAP_PRIVATE,
                file.as_raw_fd(),
                0,
            )
        };
        if at == libc::MAP_FAILED {
            return Err(io::Error::last_os_error());
        }
        Ok(Self { at, len })
    }
}
impl Deref for Mapped {
    type Target = [u8];
    fn deref(&self) -> &[u8] {
        // SAFETY: `at` maps `len` readable bytes until the drop.
        unsafe { std::slice::from_raw_parts(self.at.cast(), self.len) }
    }
}
impl Drop for Mapped {
    fn drop(&mut self) {
        // SAFETY: the mapping made in `new`, unmapped once.
        unsafe { libc::munmap(self.at, self.len) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_every_byte() {
        for size in [0, 1, MEMORY, MEMORY + 1, MEMORY + (3 << 20) + 7] {
            let data: Vec<u8> = (0..size).map(|n| (n % 251) as u8).collect();
            let mut spool = Spool::default();
            for part in data.chunks(300_000) {
                spool.extend(part);
                if spool.full() {
                    spool.flush().unwrap()
                }
            }
            assert_eq!(spool.len(), size);
            assert_eq!(spool.file.is_some(), size > MEMORY);
            assert!(*spool.finish().unwrap() == *data);
        }
    }
}
