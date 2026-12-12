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
        serde_json::from_str(s).map_err(|_| invalid())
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
pub(super) fn pattern(s: &str, filter: bool) -> Result<Regex> {
    let captures = Regex::new(r"<([a-zA-Z_][a-zA-Z_0-9]*)>").unwrap();
    let mut expr = String::from("(?s)");
    if !filter {
        expr.push('^')
    }
    let mut last = 0;
    let mut named = false;
    for cap in captures.captures_iter(s) {
        let hit = cap.get(0).unwrap();
        if last > 0 && hit.start() == last {
            return Err(err(400, "adjacent captures"));
        }
        expr.push_str(&regex::escape(&s[last..hit.start()]));
        if &cap[1] == "_" {
            expr.push_str(".*?")
        } else if filter {
            return Err(invalid());
        } else {
            named = true;
            expr.push_str(&format!("(?P<{}>.*?)", &cap[1]))
        }
        last = hit.end();
    }
    if !filter && !named {
        return Err(err(400, "pattern requires a named capture"));
    }
    expr.push_str(&regex::escape(&s[last..]));
    if !filter {
        expr.push('$')
    }
    Regex::new(&expr).map_err(|_| invalid())
}

pub(super) fn render(rows: &mut [Line], s: &str, labels: bool) -> Result<()> {
    let mut remaining = 64usize << 20;
    let mut assignments = vec![];
    let mut line_template = Template::new("")?;
    if labels {
        let mut names = BTreeSet::new();
        for item in list(s)? {
            let (dst, src) = item.split_once('=').ok_or_else(invalid)?;
            let (dst, src) = (dst.trim(), src.trim());
            if !names.insert(dst) || dst.is_empty() || escaped(dst) != dst || src.is_empty() {
                return Err(invalid());
            }
            if src.starts_with(['"', '`']) {
                assignments.push((dst, None, Template::new(&literal(src)?)?))
            } else {
                assignments.push((dst, Some(src), Template::new("")?))
            }
        }
    } else {
        line_template = Template::new(&literal(s)?)?
    }
    for line in rows {
        if labels {
            let mut values = vec![];
            for (dst, src, template) in &assignments {
                let value = if let Some(src) = src {
                    let Some(v) = line.labels.get(*src) else {
                        continue;
                    };
                    v.clone()
                } else {
                    template.output(line)?
                };
                remaining = remaining
                    .checked_sub(value.len())
                    .ok_or(validation("template output too long"))?;
                values.push((dst, src, value));
            }
            for (dst, src, _) in &values {
                if let Some(src) = src
                    && *src != **dst
                {
                    line.labels.remove(*src);
                }
            }
            for (dst, _, value) in values {
                line.labels.insert((*dst).into(), value);
                line.metadata.remove(*dst);
                line.stream.remove(*dst);
            }
        } else {
            line.body = line_template.output(line)?;
            remaining = remaining
                .checked_sub(line.body.len())
                .ok_or(validation("template output too long"))?;
        }
    }
    Ok(())
}

pub(super) fn retain(rows: &mut [Line], s: &str, keep: bool) -> Result<()> {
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
    for line in rows {
        line.labels.retain(|k, v| {
            items
                .iter()
                .any(|(key, m)| key == k && m.as_ref().is_none_or(|f| f.is_match(v)))
                == keep
        });
    }
    Ok(())
}
