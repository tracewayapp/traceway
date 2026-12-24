//! What a statement is called: its operation and its table, without parsing the rest of it.

struct Token<'a> {
    text: &'a str,
    depth: usize,
}

fn word_byte(c: u8) -> bool {
    c == b'_' || c == b'.' || c >= 0x80 || c.is_ascii_alphanumeric()
}

fn skip_quoted(q: &[u8], start: usize, quote: u8) -> usize {
    let mut i = start + 1;
    while i < q.len() {
        if q[i] == quote {
            if q.get(i + 1) == Some(&quote) {
                i += 2;
                continue;
            }
            return i + 1;
        }
        i += 1;
    }
    q.len()
}

fn tokens(query: &str) -> Vec<Token<'_>> {
    let q = query.as_bytes();
    let (mut out, mut depth, mut i) = (Vec::new(), 0usize, 0);
    while i < q.len() {
        let c = q[i];
        if c == b'\'' {
            i = skip_quoted(q, i, b'\'');
        } else if c == b'-' && q.get(i + 1) == Some(&b'-') {
            while i < q.len() && q[i] != b'\n' {
                i += 1;
            }
        } else if c == b'/' && q.get(i + 1) == Some(&b'*') {
            match query[i + 2..].find("*/") {
                Some(end) => i += end + 4,
                None => return out,
            }
        } else if c == b'(' {
            out.push(Token { text: "(", depth });
            depth += 1;
            i += 1;
        } else if c == b')' {
            depth = depth.saturating_sub(1);
            i += 1;
        } else if c == b'"' || c == b'`' {
            let end = skip_quoted(q, i, c);
            out.push(Token {
                text: &query[i..end],
                depth,
            });
            i = end;
        } else if word_byte(c) {
            let start = i;
            while i < q.len() && word_byte(q[i]) {
                i += 1;
            }
            out.push(Token {
                text: &query[start..i],
                depth,
            });
        } else {
            i += 1;
        }
    }
    out
}

fn table(t: &Token) -> String {
    if t.text == "(" {
        return String::new();
    }
    t.text.trim_matches(['"', '`', '[', ']']).to_owned()
}

fn table_after(tokens: &[Token], keyword: &str) -> String {
    let (mut keyword, mut depth, mut i) = (keyword, 0, 0);
    while i < tokens.len() {
        let t = &tokens[i];
        if t.depth == depth && t.text.eq_ignore_ascii_case(keyword) && i + 1 < tokens.len() {
            if tokens[i + 1].text != "(" {
                return table(&tokens[i + 1]);
            }
            keyword = "FROM";
            depth += 1;
            i += 1;
        }
        i += 1;
    }
    String::new()
}

fn summarize_from(tokens: &[Token]) -> (String, String) {
    let operation = tokens[0].text.to_ascii_uppercase();
    let collection = match operation.as_str() {
        "SELECT" | "DELETE" => table_after(tokens, "FROM"),
        "INSERT" | "REPLACE" => table_after(tokens, "INTO"),
        "UPDATE" if tokens.len() > 3 && tokens[1].text.eq_ignore_ascii_case("OR") => {
            table(&tokens[3])
        }
        "UPDATE" if tokens.len() > 1 => table(&tokens[1]),
        "UPDATE" => String::new(),
        _ if tokens.len() > 2 && tokens[1].text.eq_ignore_ascii_case("TABLE") => table(&tokens[2]),
        _ => String::new(),
    };
    (operation, collection)
}

/// The operation of a statement, and the table it works on or "".
pub fn summarize(query: &str) -> (String, String) {
    let tokens = tokens(query);
    if tokens.is_empty() {
        return ("QUERY".into(), String::new());
    }
    if tokens[0].text.eq_ignore_ascii_case("WITH") {
        for (i, t) in tokens.iter().enumerate().skip(1) {
            if t.depth == 0
                && ["SELECT", "INSERT", "UPDATE", "DELETE", "REPLACE"]
                    .iter()
                    .any(|k| t.text.eq_ignore_ascii_case(k))
            {
                return summarize_from(&tokens[i..]);
            }
        }
        return ("WITH".into(), String::new());
    }
    summarize_from(&tokens)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn operations_and_tables() {
        for (sql, op, table) in [
            ("SELECT id FROM users WHERE id = ?", "SELECT", "users"),
            ("select * from (select 1 from x) y", "SELECT", "x"),
            (
                "WITH a AS (SELECT 1) DELETE FROM pages WHERE id IN a",
                "DELETE",
                "pages",
            ),
            ("WITH a AS (SELECT 1)", "WITH", ""),
            (
                "INSERT OR REPLACE INTO \"slo_buckets\" (a) VALUES (?)",
                "INSERT",
                "slo_buckets",
            ),
            ("UPDATE OR IGNORE pages SET a=1", "UPDATE", "pages"),
            ("UPDATE pages SET a=1", "UPDATE", "pages"),
            ("CREATE TABLE t (a)", "CREATE", "t"),
            ("PRAGMA optimize", "PRAGMA", ""),
            ("-- note\n/* x */ delete FROM `logs`", "DELETE", "logs"),
            ("", "QUERY", ""),
            ("SELECT 'from x' FROM y", "SELECT", "y"),
        ] {
            assert_eq!(summarize(sql), (op.to_owned(), table.to_owned()), "{sql}");
        }
    }
}
