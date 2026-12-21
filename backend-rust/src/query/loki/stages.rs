use super::template::Template;
use super::*;

pub(super) fn split(s: &str, separator: char) -> (&str, &str) {
    let mut quoted = None;
    let mut chars = s.char_indices();
    while let Some((i, c)) = chars.next() {
        if let Some(q) = quoted {
            if c == q {
                quoted = None
            } else if q == '"' && c == '\\' {
                chars.next();
            }
        } else if c == '"' || c == '`' {
            quoted = Some(c)
        } else if c == separator {
            return s.split_at(i);
        }
    }
    (s, "")
}
pub(super) fn literal(s: &str) -> Result<String> {
    if let Some(s) = s.strip_prefix('`').and_then(|v| v.strip_suffix('`')) {
        Ok(s.into())
    } else {
        crate::go_json::from_str(s).map_err(|_| invalid())
    }
}
pub(super) fn list(mut s: &str) -> Result<Vec<&str>> {
    let mut items = vec![];
    loop {
        let (item, next) = split(s, ',');
        if item.trim().is_empty() {
            return Err(invalid());
        }
        items.push(item.trim());
        if next.is_empty() {
            return Ok(items);
        }
        s = &next[1..];
    }
}
/// A Loki pattern: literal text with <name> and <_> captures.
#[derive(Default)]
pub(super) struct Pattern {
    head: String,
    /// Each capture with the literal it runs to, which only the last one may lack.
    parts: Vec<(String, String)>,
}
impl Pattern {
    pub fn new(s: &str) -> Result<Self> {
        let captures = Regex::new(r"<([a-zA-Z_][a-zA-Z_0-9]*)>").unwrap();
        let mut p = Self::default();
        let mut last = 0;
        for cap in captures.captures_iter(s) {
            let hit = cap.get(0).unwrap();
            p.literal(&s[last..hit.start()]);
            if p.parts.last().is_some_and(|(_, until)| until.is_empty()) {
                return Err(err(400, "adjacent captures"));
            }
            p.parts.push((cap[1].into(), String::new()));
            last = hit.end();
        }
        p.literal(&s[last..]);
        Ok(p)
    }
    fn literal(&mut self, s: &str) {
        self.parts
            .last_mut()
            .map_or(&mut self.head, |(_, until)| until)
            .push_str(s)
    }
    /// The captures of a line. A literal the line lacks ends the match, and the capture before it takes
    /// the rest.
    pub fn capture<'a>(&'a self, line: &'a str) -> Vec<(&'a str, &'a str)> {
        let mut out = vec![];
        let Some(mut line) = line.strip_prefix(&self.head) else {
            return out;
        };
        for (name, until) in &self.parts {
            let split = line.split_once(until).filter(|_| !until.is_empty());
            if name != "_" {
                out.push((name.as_str(), split.map_or(line, |s| s.0)))
            }
            let Some((_, rest)) = split else { break };
            line = rest
        }
        out
    }
    /// Whether the whole line fits, for `|>`.
    pub fn matches(&self, line: &str) -> bool {
        let Some(mut line) = line.strip_prefix(&self.head) else {
            return false;
        };
        let Some(((_, end), parts)) = self.parts.split_last() else {
            return line.is_empty();
        };
        for (_, until) in parts {
            let Some((_, rest)) = line.split_once(until) else {
                return false;
            };
            line = rest
        }
        line.ends_with(end)
    }
}

pub(super) fn render(s: &str, labels: bool) -> Result<(Apply, Vec<String>)> {
    if !labels {
        let source = literal(s)?;
        let template = Template::new(&source)?;
        let mut remaining = 64usize << 20;
        return Ok((
            Box::new(move |rows: &mut Vec<Line>| {
                for line in rows {
                    line.body = template.output(line)?;
                    remaining = remaining
                        .checked_sub(line.body.len())
                        .ok_or(validation("template output too long"))?;
                }
                Ok(())
            }),
            vec![source],
        ));
    }
    let mut names = BTreeSet::new();
    let mut assignments = vec![];
    let mut sources = vec![];
    for item in list(s)? {
        let (dst, src) = item.split_once('=').ok_or_else(invalid)?;
        let (dst, src) = (dst.trim(), src.trim());
        if !names.insert(dst)
            || dst.is_empty()
            || escaped(dst) != dst
            || reserved(dst)
            || src.is_empty()
        {
            return Err(invalid());
        }
        if src.starts_with(['"', '`']) {
            let source = literal(src)?;
            assignments.push((dst.to_string(), None, Some(Template::new(&source)?)));
            sources.push(source);
        } else {
            assignments.push((dst.to_string(), Some(src.to_string()), None))
        }
    }
    let mut remaining = 64usize << 20;
    Ok((
        Box::new(move |rows: &mut Vec<Line>| {
            for line in rows {
                let mut values = vec![];
                for (dst, src, template) in &assignments {
                    let value = match (src, template) {
                        (Some(src), _) => match line.labels.get(src) {
                            Some(v) => v.clone(),
                            None => continue,
                        },
                        (None, Some(template)) => match template.try_output(line)? {
                            Some(v) => v,
                            None => continue,
                        },
                        (None, None) => continue,
                    };
                    remaining = remaining
                        .checked_sub(value.len())
                        .ok_or(validation("template output too long"))?;
                    values.push((dst, src, value));
                }
                let renamed: BTreeSet<&String> = values
                    .iter()
                    .filter_map(|(dst, src, _)| src.as_ref().filter(|s| s != dst))
                    .collect();
                let written: BTreeSet<&String> = values.iter().map(|(dst, _, _)| *dst).collect();
                for (dst, src, value) in values.iter() {
                    if src.is_some() {
                        line.rename(dst, value.clone())
                    } else {
                        line.set(dst, value.clone())
                    }
                }
                for name in renamed {
                    if !written.contains(name) {
                        line.remove(name)
                    }
                }
            }
            Ok(())
        }),
        sources,
    ))
}

pub(super) fn retain(s: &str, keep: bool) -> Result<(Apply, Vec<String>)> {
    let mut items = vec![];
    for item in list(s)? {
        if escaped(item) == item {
            items.push((item.to_string(), None))
        } else {
            let v = selector(&format!("{{{item}}}"))?;
            let matcher = v.matchers.matchers.into_iter().next().ok_or_else(invalid)?;
            items.push((matcher.name.clone(), Some(matcher)));
        }
    }
    let names = items.iter().map(|(n, _)| n.clone()).collect();
    Ok((
        Box::new(move |rows: &mut Vec<Line>| {
            for line in rows {
                line.labels.retain(|k, v| {
                    items
                        .iter()
                        .any(|(key, m)| key == k && m.as_ref().is_none_or(|f| f.is_match(v)))
                        == keep
                });
                line.tidy();
            }
            Ok(())
        }),
        names,
    ))
}
