//! The `.env` file, in the dialect of godotenv 1.5.1. Parsers disagree on unquoted spaces, `$`, `\`
//! and repeated names, and the same file configures the Go server.

use regex::bytes::{Captures, Regex};
use std::{borrow::Cow, env, ffi::OsStr, os::unix::ffi::OsStrExt, sync::LazyLock};

type Vars = Vec<(Vec<u8>, Vec<u8>)>;

/// Sets what `.env` holds and the environment does not. A file with an error sets nothing.
/// Refuses to mutate the process environment if more than one OS thread is running.
#[expect(unsafe_code)]
pub fn load_if_single_threaded() {
    if !is_single_threaded() {
        return;
    }
    // SAFETY: verified above that this process currently has only one OS thread.
    unsafe { load() };
}

fn is_single_threaded() -> bool {
    #[cfg(target_os = "linux")]
    {
        std::fs::read_to_string("/proc/self/status")
            .ok()
            .and_then(|status| {
                status
                    .lines()
                    .find_map(|line| line.strip_prefix("Threads:"))
                    .and_then(|value| value.trim().parse::<usize>().ok())
            })
            == Some(1)
    }
    #[cfg(not(target_os = "linux"))]
    {
        false
    }
}

/// Sets what `.env` holds and the environment does not. A file with an error sets nothing.
///
/// # Safety
/// No other thread may exist yet.
#[expect(unsafe_code)]
pub unsafe fn load() {
    let Ok(file) = std::fs::read(".env") else {
        return;
    };
    let vars = match parse(&file) {
        Ok(vars) => vars,
        Err(e) => {
            // Never the text around the error: it may be a secret.
            eprintln!("WARNING: ignoring the whole .env file: {e}");
            return;
        }
    };
    let set: Vec<_> = vars
        .into_iter()
        .filter(|(k, v)| !k.is_empty() && !k.contains(&0) && !v.contains(&0))
        .filter(|(k, _)| env::var_os(OsStr::from_bytes(k)).is_none())
        .collect();
    for (key, value) in set {
        // SAFETY: the caller promises that no other thread reads the environment.
        unsafe { env::set_var(OsStr::from_bytes(&key), OsStr::from_bytes(&value)) }
    }
}

/// A space within a line. U+0085 and U+00A0 are also what those bytes of other encodings read as.
fn space(c: char) -> bool {
    matches!(
        c,
        '\t' | '\u{b}' | '\u{c}' | '\r' | ' ' | '\u{85}' | '\u{a0}'
    )
}

fn trim_start(src: &[u8], skip: impl Fn(char) -> bool) -> &[u8] {
    let text = String::from_utf8_lossy(src);
    // A replacement character is never skipped, so the offset is the same in both.
    &src[text.len() - text.trim_start_matches(skip).len()..]
}

fn parse(src: &[u8]) -> Result<Vars, String> {
    static LINES: LazyLock<Regex> = LazyLock::new(|| Regex::new("\r\n").unwrap());
    let src = LINES.replace_all(src, &b"\n"[..]);
    let mut rest = &src[..];
    let mut vars = Vars::new();
    loop {
        rest = trim_start(rest, char::is_whitespace);
        match rest.first() {
            None => return Ok(vars),
            Some(b'#') => match rest.iter().position(|b| *b == b'\n') {
                None => return Ok(vars),
                Some(end) => rest = &rest[end..],
            },
            Some(_) => {
                let line = src.len() - rest.len();
                let line = 1 + src[..line].iter().filter(|b| **b == b'\n').count();
                let (key, left) = name(rest).map_err(|e| format!("line {line}: {e}"))?;
                let (value, left) = value(left, &vars).map_err(|e| format!("line {line}: {e}"))?;
                match vars.iter_mut().find(|(k, _)| *k == key) {
                    Some(var) => var.1 = value,
                    None => vars.push((key, value)),
                }
                rest = left;
            }
        }
    }
}

fn name(src: &[u8]) -> Result<(Vec<u8>, &[u8]), &'static str> {
    let src = match src.strip_prefix(b"export") {
        Some(rest) if trim_start(rest, space).len() < rest.len() => trim_start(rest, space),
        _ => src,
    };
    if src.is_empty() {
        return Err("export without a variable");
    }
    let mut key = &src[..0];
    let mut offset = 0;
    for (i, byte) in src.iter().enumerate() {
        let c = char::from(*byte);
        if matches!(c, '=' | ':') {
            (key, offset) = (&src[..i], i + 1);
            break;
        }
        if !(space(c) || c.is_alphabetic() || c.is_numeric() || matches!(c, '_' | '.')) {
            return Err("unexpected character in variable name");
        }
    }
    let kept = String::from_utf8_lossy(key).trim_end().len();
    let key = if std::str::from_utf8(key).is_ok() {
        &key[..kept]
    } else {
        key
    };
    Ok((key.to_vec(), trim_start(&src[offset..], space)))
}

fn value<'a>(src: &'a [u8], vars: &Vars) -> Result<(Vec<u8>, &'a [u8]), &'static str> {
    if let Some(&quote @ (b'\'' | b'"')) = src.first() {
        let end = (1..src.len())
            .find(|i| src[*i] == quote && src[i - 1] != b'\\')
            .ok_or("unterminated quoted value")?;
        let mut value = &src[..end];
        while let Some(shorter) = value.strip_prefix(&[quote]) {
            value = shorter;
        }
        while let Some(shorter) = value.strip_suffix(&[quote]) {
            value = shorter;
        }
        let value = if quote == b'"' {
            expand(&unescape(value), vars)
        } else {
            value.to_vec()
        };
        return Ok((value, &src[end + 1..]));
    }
    let end = src
        .iter()
        .position(|b| matches!(b, b'\n' | b'\r'))
        .unwrap_or(src.len());
    let line: Vec<char> = String::from_utf8_lossy(&src[..end]).chars().collect();
    // The last " #" starts the comment, not the first.
    let kept = (1..line.len())
        .rev()
        .find(|i| line[*i] == '#' && space(line[i - 1]))
        .unwrap_or(line.len());
    let text: String = line[..kept].iter().collect();
    Ok((
        expand(text.trim_matches(space).as_bytes(), vars),
        &src[end..],
    ))
}

fn unescape(value: &[u8]) -> Vec<u8> {
    static ESCAPE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\\.").unwrap());
    static OTHERS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\\([^$])").unwrap());
    let lines = ESCAPE.replace_all(value, |c: &Captures| match &c[0] {
        br"\n" => b"\n".to_vec(),
        br"\r" => b"\r".to_vec(),
        other => other.to_vec(),
    });
    OTHERS.replace_all(&lines, &b"$1"[..]).into_owned()
}

// `$NAME` and `${NAME}` stand for a variable set above in the file, never for one of the environment.
fn expand(value: &[u8], vars: &Vars) -> Vec<u8> {
    static VAR: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"(\\)?\$\(?\{?([A-Z0-9_]+)?\}?").unwrap());
    let expanded: Cow<[u8]> = VAR.replace_all(value, |c: &Captures| {
        if c.get(1).is_some() {
            return c[0][1..].to_vec();
        }
        let Some(name) = c.get(2) else {
            return c[0].to_vec();
        };
        let var = vars.iter().find(|(k, _)| k == name.as_bytes());
        var.map(|(_, v)| v.clone()).unwrap_or_default()
    });
    expanded.into_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn read(file: &str) -> Result<Vec<(String, String)>, String> {
        let text = |b: Vec<u8>| String::from_utf8(b).unwrap();
        let vars = parse(file.as_bytes())?;
        Ok(vars.into_iter().map(|(k, v)| (text(k), text(v))).collect())
    }

    // Every expectation is what godotenv 1.5.1 returned for the same file.
    #[test]
    fn quotes_comments_and_expansions() {
        for (file, want) in [
            ("A=Company SSO", "Company SSO"),
            ("A=Alerts <a@example.com> # who", "Alerts <a@example.com>"),
            ("A=one\nA=two", "two"),
            ("A: yaml", "yaml"),
            ("export A = spaced ", "spaced"),
            ("A=pa$$word", "pa$$word"),
            ("A=pa$word", "pa$word"),
            ("A=pa$WORD-x", "pa-x"),
            ("A='pa$WORD \\n # x'", "pa$WORD \\n # x"),
            ("A=\"pa\\$WORD\\n\"", "pa$WORD\n"),
            ("B=b\nA=${B}/$B/$(B)", "b/b/b)"),
            ("A=$HOME", ""),
            ("A=it's\\here", "it's\\here"),
            ("A=x#y", "x#y"),
            ("A=x #y #z", "x #y"),
            ("A=\r\n", ""),
            ("A='one\ntwo'", "one\ntwo"),
        ] {
            let vars = read(file).unwrap();
            let (_, value) = vars.iter().find(|(k, _)| k == "A").unwrap();
            assert_eq!(value, want, "{file:?}");
        }
    }

    #[test]
    fn an_error_rejects_the_whole_file_and_keeps_its_text_private() {
        for file in [
            "A=1\nJWT-SECRET=hunter2",
            "A=1\nB='hunter2",
            "A=1\nhunter2\nB=2",
            "A=1\nexport ",
        ] {
            let error = read(file).unwrap_err();
            assert!(error.starts_with("line 2: "), "{error}");
            assert!(!error.contains("hunter2"), "{error}");
        }
    }
}
