//! The `?` placeholders of a statement, which neither database understands.

/// Replaces each placeholder by what `marker` has for its position, counted from 1, and the statement
/// before it. A `?` within quotes or a comment is none.
pub fn replace(sql: &str, mut marker: impl FnMut(usize, &str) -> String) -> String {
    let bytes = sql.as_bytes();
    let mut result = String::with_capacity(sql.len());
    let (mut copied, mut at, mut highest) = (0, 0, 0_usize);
    while at < bytes.len() {
        if bytes[at] != b'?' {
            at = token_end(sql, at);
            // Most of a statement is neither a placeholder nor what could hide one.
            at += bytes[at..]
                .iter()
                .take_while(|b| b.is_ascii_alphanumeric() || matches!(b, b' ' | b',' | b'_'))
                .count();
            continue;
        }
        let digits = bytes[at + 1..].iter().take_while(|b| b.is_ascii_digit());
        let end = at + 1 + digits.count();
        // As in SQLite, an anonymous one follows the largest position so far.
        let position = if end == at + 1 {
            highest.saturating_add(1)
        } else {
            sql[at + 1..end].parse().unwrap_or(0)
        };
        highest = highest.max(position);
        result.push_str(&sql[copied..at]);
        result.push_str(&marker(position, &sql[..at]));
        (copied, at) = (end, end);
    }
    result.push_str(&sql[copied..]);
    result
}

/// Where the quoted text or the comment that starts at `at` ends, else the next byte.
fn token_end(sql: &str, at: usize) -> usize {
    let bytes = sql.as_bytes();
    match bytes[at] {
        b'\'' | b'"' | b'`' => quote_end(bytes, at),
        b'-' if bytes.get(at + 1) == Some(&b'-') => {
            sql[at..].find('\n').map_or(bytes.len(), |line| at + line)
        }
        b'/' if bytes.get(at + 1) == Some(&b'*') => comment_end(bytes, at),
        b'$' => dollar_quote_end(sql, at),
        _ => at + 1,
    }
}

/// A doubled quote stands for one within the text.
fn quote_end(bytes: &[u8], at: usize) -> usize {
    let quote = bytes[at];
    let mut at = at + 1;
    while at < bytes.len() {
        at += 1;
        if bytes[at - 1] == quote {
            if bytes.get(at) != Some(&quote) {
                break;
            }
            at += 1;
        }
    }
    at
}

fn comment_end(bytes: &[u8], at: usize) -> usize {
    let (mut at, mut depth) = (at + 2, 1);
    while at < bytes.len() && depth > 0 {
        match bytes.get(at..at + 2) {
            Some(b"/*") => {
                depth += 1;
                at += 2;
            }
            Some(b"*/") => {
                depth -= 1;
                at += 2;
            }
            _ => at += 1,
        }
    }
    at
}

fn dollar_quote_end(sql: &str, at: usize) -> usize {
    let bytes = sql.as_bytes();
    let is_name = |b: &&u8| b.is_ascii_alphanumeric() || **b == b'_';
    let end = at + 1 + bytes[at + 1..].iter().take_while(is_name).count();
    if bytes.get(end) != Some(&b'$') {
        return end;
    }
    let tag = &sql[at..=end];
    let text = end + 1;
    sql[text..]
        .find(tag)
        .map_or(bytes.len(), |length| text + length + tag.len())
}

#[cfg(test)]
mod tests {
    #[test]
    fn only_placeholders_are_replaced() {
        let sql = r#"SELECT '?9', 'it''s ?', "?", `?`, /* ?1 /* ? */ ? */ ?3, ?1, ?, ?3,
            $$ ? $$, $body$ ? $body$, -- ?
            ? FROM t WHERE k='é?'"#;
        assert_eq!(
            super::replace(sql, |position, _| format!("${position}")),
            r#"SELECT '?9', 'it''s ?', "?", `?`, /* ?1 /* ? */ ? */ $3, $1, $4, $3,
            $$ ? $$, $body$ ? $body$, -- ?
            $5 FROM t WHERE k='é?'"#
        );
        for unfinished in ["'?", "$a$ ?", "/* ?", "-- ?", "$"] {
            assert_eq!(super::replace(unfinished, |_, _| String::new()), unfinished);
        }
    }
}
