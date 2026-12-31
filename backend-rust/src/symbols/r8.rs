//! Android stack traces and the R8/ProGuard mappings that undo their obfuscation. What this
//! prints decides an issue's hash.

use std::{
    collections::HashMap,
    num::{IntErrorKind, ParseIntError},
};

const MAX_FRAMES: usize = 50;

#[derive(Clone, Copy, Default)]
struct Span(u32, u32);

struct Class {
    original: Span,
    /// In the order of the file within one obfuscated name.
    members: Vec<Member>,
}
#[derive(Clone, Copy)]
struct Member {
    obfuscated: Span,
    class: Span,
    method: Span,
    obfuscated_lines: Option<(i64, i64)>,
    lines: Option<(i64, i64)>,
    synthesized: bool,
}
pub struct Mapping {
    text: Vec<u8>,
    classes: Vec<Class>,
    index: HashMap<Box<[u8]>, usize>,
    /// The source file of an original class.
    files: HashMap<Box<[u8]>, Span>,
}

fn blank(c: u8) -> bool {
    matches!(c, b' ' | b'\t' | b'\n' | 0x0c | b'\r')
}
fn has_blank(s: &[u8]) -> bool {
    s.iter().any(|c| blank(*c))
}
fn find(s: &[u8], what: &[u8]) -> Option<usize> {
    memchr::memmem::find(s, what)
}
fn number(s: &[u8], at: usize) -> Option<(i64, usize)> {
    let digits = s
        .get(at..)?
        .iter()
        .take_while(|c| c.is_ascii_digit())
        .count();
    let value = s[at..at + digits].iter().fold(0i64, |n, c| {
        n.wrapping_mul(10).wrapping_add(i64::from(c - b'0'))
    });
    (digits > 0).then_some((value, at + digits))
}

/// `original -> obfuscated:`
fn class_line(line: &[u8]) -> Option<(&[u8], &[u8])> {
    let at = find(line, b" -> ").filter(|i| *i > 0)?;
    let (original, obfuscated) = (&line[..at], line[at + 4..].strip_suffix(b":")?);
    (!obfuscated.is_empty() && !has_blank(original) && !has_blank(obfuscated))
        .then_some((original, obfuscated))
}
fn source_file(mut line: &[u8]) -> Option<&[u8]> {
    const MARKER: &[u8] = br#""id":"sourceFile","fileName":""#;
    loop {
        let at = find(line, MARKER)?;
        let name = &line[at + MARKER.len()..];
        if let Some(end) = memchr::memchr(b'"', name).filter(|end| *end > 0) {
            return Some(&name[..end]);
        }
        line = &line[at + 1..]
    }
}

struct Parsed<'a> {
    obfuscated: &'a [u8],
    class: &'a [u8],
    method: &'a [u8],
    obfuscated_lines: Option<(i64, i64)>,
    lines: Option<(i64, i64)>,
}
/// `    1:3:void method(int):10:12 -> a`, both line ranges optional.
fn method_line<'a>(line: &'a [u8], class: &'a [u8]) -> Option<Parsed<'a>> {
    let at = line.iter().take_while(|c| blank(**c)).count();
    if at == 0 || at == line.len() {
        return None;
    }
    let ranged = || {
        let (start, i) = number(line, at)?;
        let (end, i) = (line.get(i) == Some(&b':')).then(|| number(line, i + 1))??;
        (line.get(i) == Some(&b':')).then(|| method_rest(line, i + 1, class, Some((start, end))))?
    };
    ranged().or_else(|| method_rest(line, at, class, None))
}
fn method_rest<'a>(
    line: &'a [u8],
    at: usize,
    class: &'a [u8],
    obfuscated_lines: Option<(i64, i64)>,
) -> Option<Parsed<'a>> {
    let returns = memchr::memchr(b' ', &line[at..]).filter(|n| *n > 0)?;
    let start = at + returns + 1;
    let name = memchr::memchr2(b' ', b'(', &line[start..]).filter(|n| *n > 0)?;
    let mut at = start + name;
    if line[at] != b'(' {
        return None;
    }
    let method = &line[start..at];
    at += memchr::memchr(b')', &line[at..])? + 1;
    let mut lines = None;
    if line.get(at) == Some(&b':') {
        let (first, i) = number(line, at + 1)?;
        (lines, at) = (Some((first, first)), i);
        if line.get(at) == Some(&b':') {
            let (last, i) = number(line, at + 1)?;
            (lines, at) = (Some((first, last)), i)
        }
    }
    let obfuscated = line[at..].strip_prefix(b" -> ")?;
    if obfuscated.is_empty() || has_blank(obfuscated) {
        return None;
    }
    let (class, method) = match memchr::memrchr(b'.', method) {
        Some(dot) => (&method[..dot], &method[dot + 1..]),
        None => (class, method),
    };
    Some(Parsed {
        obfuscated,
        class,
        method,
        obfuscated_lines,
        lines,
    })
}

/// Whether the start of a file reads like a mapping.
pub fn looks_like(data: &[u8]) -> bool {
    data[..data.len().min(1 << 16)]
        .split(|c| *c == b'\n')
        .take(401)
        .any(|line| line.starts_with(b"# compiler: R8") || class_line(line).is_some())
}

impl Mapping {
    pub fn parse(text: Vec<u8>) -> Mapping {
        let span = |s: &[u8]| {
            let start = s.as_ptr() as usize - text.as_ptr() as usize;
            Span(start as u32, (start + s.len()) as u32)
        };
        let mut classes: Vec<Class> = vec![];
        let mut index: HashMap<Box<[u8]>, usize> = HashMap::new();
        let mut files: HashMap<Box<[u8]>, Span> = HashMap::new();
        let mut current: Option<(usize, &[u8])> = None;
        // Whether a comment here speaks of the last member read.
        let mut member = false;
        for line in text.split(|c| *c == b'\n').filter(|l| !l.is_empty()) {
            if line.trim_ascii_start().starts_with(b"#") {
                let Some((class, original)) = current else {
                    continue;
                };
                if let Some(file) = source_file(line) {
                    files.insert(original.into(), span(file));
                }
                if member
                    && find(line, b"com.android.tools.r8.synthesized").is_some()
                    && let Some(last) = classes[class].members.last_mut()
                {
                    last.synthesized = true
                }
                continue;
            }
            member = false;
            if !blank(line[0]) {
                if let Some((original, obfuscated)) = class_line(line) {
                    let class = *index.entry(obfuscated.into()).or_insert_with(|| {
                        classes.push(Class {
                            original: span(original),
                            members: vec![],
                        });
                        classes.len() - 1
                    });
                    classes[class].original = span(original);
                    current = Some((class, original))
                }
                continue;
            }
            let Some((class, original)) = current else {
                continue;
            };
            if let Some(m) = method_line(line, original) {
                classes[class].members.push(Member {
                    obfuscated: span(m.obfuscated),
                    class: span(m.class),
                    method: span(m.method),
                    obfuscated_lines: m.obfuscated_lines,
                    lines: m.lines,
                    synthesized: false,
                });
                member = true
            }
        }
        let mut mapping = Mapping {
            classes,
            index,
            files,
            text,
        };
        let text = std::mem::take(&mut mapping.text);
        for class in &mut mapping.classes {
            class
                .members
                .sort_by_key(|m| &text[m.obfuscated.0 as usize..m.obfuscated.1 as usize]);
            class.members.shrink_to_fit()
        }
        mapping.text = text;
        mapping
    }
    pub fn is_empty(&self) -> bool {
        self.classes.is_empty()
    }
    pub fn size(&self) -> usize {
        let members: usize = self.classes.iter().map(|c| c.members.capacity()).sum();
        self.text.len()
            + members * size_of::<Member>()
            + self.classes.len() * 2 * (size_of::<Class>() + 64)
    }
    fn at(&self, span: Span) -> &[u8] {
        &self.text[span.0 as usize..span.1 as usize]
    }
    fn class(&self, obfuscated: &[u8]) -> Option<&Class> {
        self.index.get(obfuscated).map(|i| &self.classes[*i])
    }
    /// The file of an original class: the mapping's, or the outer class's name as a Java file.
    fn file(&self, class: &[u8]) -> Vec<u8> {
        if let Some(file) = self.files.get(class) {
            return self.at(*file).to_vec();
        }
        let name = class.rsplit(|c| *c == b'.').next().unwrap_or(class);
        let name = name.split(|c| *c == b'$').next().unwrap_or(name);
        if name.is_empty() {
            return vec![];
        }
        [name, b".java"].concat()
    }

    pub fn retrace(&self, text: &str) -> String {
        let mut out: Vec<u8> = Vec::with_capacity(text.len() * 2);
        let mut emitted = 0;
        for line in text.trim_end_matches('\n').split('\n') {
            let frame = scan(line).filter(|_| emitted < MAX_FRAMES);
            if let Some(n) = frame.and_then(|frame| self.frame(frame, &mut out)) {
                emitted += n;
                continue;
            }
            self.replace_classes(line.as_bytes(), &mut out);
            out.push(b'\n')
        }
        String::from_utf8(out)
            .unwrap_or_else(|e| String::from_utf8_lossy(e.as_bytes()).into_owned())
    }
    /// Writes the frames an obfuscated one stands for and says how many; None when its class is
    /// not in the mapping.
    fn frame(&self, (indent, method, location): Frame, out: &mut Vec<u8>) -> Option<usize> {
        let (class, method) = method.rsplit_once('.')?;
        let (class, method) = (self.class(class.as_bytes())?, method.as_bytes());
        let line = location
            .rsplit_once(':')
            .map_or(0, |(_, line)| line_number(line));
        let mut write = |class: &[u8], method: &[u8], file: &[u8], line: String| {
            for part in [indent.as_bytes(), b"at ", class, b".", method, b"(", file] {
                out.extend(part)
            }
            out.extend(line.as_bytes());
            out.extend(b")\n")
        };
        let first = class
            .members
            .partition_point(|m| self.at(m.obfuscated) < method);
        let mut count = 0;
        for m in class.members[first..]
            .iter()
            .take_while(|m| self.at(m.obfuscated) == method)
            .filter(|m| !m.synthesized)
            .filter(|m| {
                m.obfuscated_lines
                    .is_none_or(|(start, end)| (start..=end).contains(&line))
            })
        {
            let original = match (m.lines, m.obfuscated_lines) {
                (None, _) => line,
                (Some((first, last)), Some((start, end))) if end > start && last > first => {
                    first.wrapping_add(line.wrapping_sub(start))
                }
                (Some((first, _)), _) => first,
            };
            let class = self.at(m.class);
            write(
                class,
                self.at(m.method),
                &self.file(class),
                format!(":{original}"),
            );
            count += 1
        }
        if count == 0 {
            let suffix = if line > 0 {
                format!(":{line}")
            } else {
                String::new()
            };
            let class = self.at(class.original);
            write(class, method, &self.file(class), suffix);
            count = 1
        }
        Some(count)
    }
    fn replace_classes(&self, line: &[u8], out: &mut Vec<u8>) {
        let start_of = |c: u8| c == b'_' || c == b'$' || c.is_ascii_alphabetic();
        let mut i = 0;
        while i < line.len() {
            let start = i;
            i += 1;
            if !start_of(line[start]) {
                out.push(line[start]);
                continue;
            }
            while i < line.len() {
                if start_of(line[i]) || line[i].is_ascii_digit() {
                    i += 1
                } else if line[i] == b'.' && line.get(i + 1).is_some_and(|c| start_of(*c)) {
                    i += 2
                } else {
                    break;
                }
            }
            let name = &line[start..i];
            out.extend(self.class(name).map_or(name, |c| self.at(c.original)))
        }
    }
}

/// A line number that is 0 when it is none, and the nearest number when it is too large.
fn line_number(s: &str) -> i64 {
    s.parse().unwrap_or_else(|e: ParseIntError| match e.kind() {
        IntErrorKind::PosOverflow => i64::MAX,
        IntErrorKind::NegOverflow => i64::MIN,
        _ => 0,
    })
}

/// A frame's indent, method and location.
type Frame<'a> = (&'a str, &'a str, &'a str);
/// `    at class.method(location)`
fn scan(line: &str) -> Option<Frame<'_>> {
    let blank = |c: char| c.is_ascii() && blank(c as u8);
    let rest = line.trim_start_matches(blank);
    let indent = &line[..line.len() - rest.len()];
    let rest = rest.strip_prefix("at")?;
    let content = rest.trim_start_matches(blank);
    if content.len() == rest.len() {
        return None;
    }
    let content = content.trim_end_matches(blank).strip_suffix(')')?;
    let at = content.rfind('(').filter(|at| *at > 0)?;
    Some((indent, &content[..at], &content[at + 1..]))
}
pub fn is_trace(text: &str) -> bool {
    text.split('\n').any(|line| scan(line).is_some())
}
