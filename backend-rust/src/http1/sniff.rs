//! Go's http.DetectContentType.

enum Sig {
    Html(&'static [u8]),
    Masked(&'static [u8], &'static [u8], bool, &'static str),
    Exact(&'static [u8], &'static str),
    Mp4,
    Text,
}

const HTML: &str = "text/html; charset=utf-8";
const FF4: &[u8] = b"\xFF\xFF\xFF\xFF\x00\x00\x00\x00\xFF\xFF\xFF\xFF";

static SIGS: &[Sig] = &[
    Sig::Html(b"<!DOCTYPE HTML"),
    Sig::Html(b"<HTML"),
    Sig::Html(b"<HEAD"),
    Sig::Html(b"<SCRIPT"),
    Sig::Html(b"<IFRAME"),
    Sig::Html(b"<H1"),
    Sig::Html(b"<DIV"),
    Sig::Html(b"<FONT"),
    Sig::Html(b"<TABLE"),
    Sig::Html(b"<A"),
    Sig::Html(b"<STYLE"),
    Sig::Html(b"<TITLE"),
    Sig::Html(b"<B"),
    Sig::Html(b"<BODY"),
    Sig::Html(b"<BR"),
    Sig::Html(b"<P"),
    Sig::Html(b"<!--"),
    Sig::Masked(b"\xFF\xFF\xFF\xFF\xFF", b"<?xml", true, "text/xml; charset=utf-8"),
    Sig::Exact(b"%PDF-", "application/pdf"),
    Sig::Exact(b"%!PS-Adobe-", "application/postscript"),
    Sig::Masked(b"\xFF\xFF\x00\x00", b"\xFE\xFF\x00\x00", false, "text/plain; charset=utf-16be"),
    Sig::Masked(b"\xFF\xFF\x00\x00", b"\xFF\xFE\x00\x00", false, "text/plain; charset=utf-16le"),
    Sig::Masked(b"\xFF\xFF\xFF\x00", b"\xEF\xBB\xBF\x00", false, "text/plain; charset=utf-8"),
    Sig::Exact(b"\x00\x00\x01\x00", "image/x-icon"),
    Sig::Exact(b"\x00\x00\x02\x00", "image/x-icon"),
    Sig::Exact(b"BM", "image/bmp"),
    Sig::Exact(b"GIF87a", "image/gif"),
    Sig::Exact(b"GIF89a", "image/gif"),
    Sig::Masked(
        b"\xFF\xFF\xFF\xFF\x00\x00\x00\x00\xFF\xFF\xFF\xFF\xFF\xFF",
        b"RIFF\x00\x00\x00\x00WEBPVP",
        false,
        "image/webp",
    ),
    Sig::Exact(b"\x89PNG\x0D\x0A\x1A\x0A", "image/png"),
    Sig::Exact(b"\xFF\xD8\xFF", "image/jpeg"),
    Sig::Masked(FF4, b"FORM\x00\x00\x00\x00AIFF", false, "audio/aiff"),
    Sig::Masked(b"\xFF\xFF\xFF", b"ID3", false, "audio/mpeg"),
    Sig::Masked(b"\xFF\xFF\xFF\xFF\xFF", b"OggS\x00", false, "application/ogg"),
    Sig::Masked(b"\xFF\xFF\xFF\xFF\xFF\xFF\xFF\xFF", b"MThd\x00\x00\x00\x06", false, "audio/midi"),
    Sig::Masked(FF4, b"RIFF\x00\x00\x00\x00AVI ", false, "video/avi"),
    Sig::Masked(FF4, b"RIFF\x00\x00\x00\x00WAVE", false, "audio/wave"),
    Sig::Mp4,
    Sig::Exact(b"\x1A\x45\xDF\xA3", "video/webm"),
    Sig::Masked(
        b"\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\xFF\xFF",
        b"\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00LP",
        false,
        "application/vnd.ms-fontobject",
    ),
    Sig::Exact(b"\x00\x01\x00\x00", "font/ttf"),
    Sig::Exact(b"OTTO", "font/otf"),
    Sig::Exact(b"ttcf", "font/collection"),
    Sig::Exact(b"wOFF", "font/woff"),
    Sig::Exact(b"wOF2", "font/woff2"),
    Sig::Exact(b"\x1F\x8B\x08", "application/x-gzip"),
    Sig::Exact(b"PK\x03\x04", "application/zip"),
    Sig::Exact(b"Rar!\x1A\x07\x00", "application/x-rar-compressed"),
    Sig::Exact(b"Rar!\x1A\x07\x01\x00", "application/x-rar-compressed"),
    Sig::Exact(b"\x00\x61\x73\x6D", "application/wasm"),
    Sig::Text,
];

fn matches(sig: &Sig, data: &[u8], ws: usize) -> bool {
    match *sig {
        Sig::Html(h) => {
            let data = &data[ws..];
            data.len() > h.len()
                && h.iter()
                    .zip(data)
                    .all(|(&b, &d)| b == if b.is_ascii_uppercase() { d & 0xDF } else { d })
                && matches!(data[h.len()], b' ' | b'>')
        }
        Sig::Masked(mask, pat, skip, _) => {
            let data = if skip { &data[ws..] } else { data };
            data.len() >= pat.len()
                && pat
                    .iter()
                    .zip(mask)
                    .zip(data)
                    .all(|((&p, &m), &d)| d & m == p)
        }
        Sig::Exact(sig, _) => data.starts_with(sig),
        Sig::Mp4 => {
            if data.len() < 12 {
                return false;
            }
            let size = u32::from_be_bytes(data[..4].try_into().unwrap()) as usize;
            if data.len() < size || !size.is_multiple_of(4) || &data[4..8] != b"ftyp" {
                return false;
            }
            (8..size)
                .step_by(4)
                .any(|st| st != 12 && &data[st..st + 3] == b"mp4")
        }
        Sig::Text => !data[ws..].iter().any(|&b| {
            b <= 0x08 || b == 0x0B || (0x0E..=0x1A).contains(&b) || (0x1C..=0x1F).contains(&b)
        }),
    }
}

pub fn detect(data: &[u8]) -> &'static str {
    let data = &data[..data.len().min(512)];
    let ws = data
        .iter()
        .position(|b| !matches!(b, b'\t' | b'\n' | b'\x0c' | b'\r' | b' '))
        .unwrap_or(data.len());
    for sig in SIGS {
        if matches(sig, data, ws) {
            return match *sig {
                Sig::Html(_) => HTML,
                Sig::Masked(.., ct) | Sig::Exact(_, ct) => ct,
                Sig::Mp4 => "video/mp4",
                Sig::Text => "text/plain; charset=utf-8",
            };
        }
    }
    "application/octet-stream"
}

#[cfg(test)]
mod tests {
    #[test]
    fn sniffs_like_go() {
        for (data, ct) in [
            (&b"  <!doctype html><p>"[..], "text/html; charset=utf-8"),
            (b"{\"a\":1}", "text/plain; charset=utf-8"),
            (b"\x89PNG\x0D\x0A\x1A\x0Axx", "image/png"),
            (b"\x00\x01", "application/octet-stream"),
            (b"<?xml version", "text/xml; charset=utf-8"),
        ] {
            assert_eq!(super::detect(data), ct);
        }
    }
}
