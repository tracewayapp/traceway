//! Go's regular expressions on the regex crate, with Go's error messages.
use regex::Regex;

pub(crate) fn compile(pattern: &str) -> Result<Regex, String> {
    build(pattern, "", "")
}
/// As a label matcher: anchored at both ends, a dot matching a newline too.
pub(crate) fn matcher(pattern: &str) -> Result<Regex, String> {
    build(pattern, "^(?s:", ")$")
}
fn build(pattern: &str, open: &str, close: &str) -> Result<Regex, String> {
    let translated = translate(pattern);
    // On its own first, so that a pattern cannot close the group around it.
    Regex::new(&translated)
        .and_then(|re| match open {
            "" => Ok(re),
            _ => Regex::new(&format!("{open}{translated}{close}")),
        })
        .map_err(|e| {
            let reason = reason(pattern, &translated, &e.to_string());
            format!("error parsing regexp: {reason}")
        })
}

// Go reads a brace that starts no repetition and a bracket inside a class
// literally, \Q..\E and octal escapes, and its \d, \w, \s and \b know ASCII only.
fn translate(pattern: &str) -> String {
    let chars: Vec<char> = pattern.chars().collect();
    let find = |from: usize, end: &[char]| {
        (from..chars.len())
            .find(|&at| chars[at..].starts_with(end))
            .unwrap_or(chars.len())
    };
    let octal = |at: usize| chars.get(at).and_then(|c| c.to_digit(8));
    let mut out = String::with_capacity(pattern.len() + 8);
    let (mut i, mut class) = (0, false);
    while i < chars.len() {
        let (c, next) = (chars[i], chars.get(i + 1).copied());
        i += 1;
        match (c, next) {
            ('\\', Some(e)) => {
                i += 1;
                match e {
                    'Q' if !class => {
                        let end = find(i, &['\\', 'E']);
                        out += &regex::escape(&chars[i..end].iter().collect::<String>());
                        i = end + 2;
                    }
                    '0'..='7' if e == '0' || octal(i).is_some() => {
                        let mut code = e as u32 - '0' as u32;
                        for _ in 0..2 {
                            let Some(digit) = octal(i) else { break };
                            code = code * 8 + digit;
                            i += 1;
                        }
                        out += &format!("\\x{{{code:x}}}");
                    }
                    'd' => out += "[0-9]",
                    'D' => out += "[^0-9]",
                    'w' => out += "[0-9A-Za-z_]",
                    'W' => out += "[^0-9A-Za-z_]",
                    's' => out += "[\\t\\n\\f\\r ]",
                    'S' => out += "[^\\t\\n\\f\\r ]",
                    'b' if !class => out += "(?-u:\\b)",
                    '<' | '>' => out.push(e),
                    _ => {
                        out.extend(['\\', e]);
                        if matches!(e, 'p' | 'P' | 'x') && chars.get(i) == Some(&'{') {
                            let end = (find(i, &['}']) + 1).min(chars.len());
                            out.extend(&chars[i..end]);
                            i = end;
                        }
                    }
                }
            }
            ('[', _) if !class => {
                class = true;
                out.push('[');
                if next == Some('^') {
                    out.push('^');
                    i += 1;
                }
                if chars.get(i) == Some(&']') {
                    out += "\\]";
                    i += 1;
                }
            }
            ('[', Some(':')) if find(i, &[':', ']']) < chars.len() => {
                let end = find(i, &[':', ']']) + 2;
                out.extend(&chars[i - 1..end]);
                i = end;
            }
            ('[' | '&' | '~', _) if class => out.extend(['\\', c]),
            (']', _) if class => {
                class = false;
                out.push(']');
            }
            ('{', _) if !class => {
                let end = find(i, &['}']);
                let count: String = chars[i..end].iter().collect();
                let (least, most) = count.split_once(',').unwrap_or((&count, ""));
                let digits = |s: &str| s.bytes().all(|b| b.is_ascii_digit());
                if end == chars.len() || least.is_empty() || !digits(least) || !digits(most) {
                    out.push('\\');
                }
                out.push('{');
            }
            _ => out.push(c),
        }
    }
    out
}

fn reason(pattern: &str, translated: &str, message: &str) -> String {
    let lines: Vec<&str> = message.lines().collect();
    let reason = lines
        .last()
        .map_or(message, |line| line.strip_prefix("error: ").unwrap_or(line));
    let marked = lines
        .iter()
        .find(|line| line.trim_start().starts_with('^') && line.trim().chars().all(|c| c == '^'))
        .and_then(|line| {
            let start = line
                .chars()
                .take_while(|c| *c == ' ')
                .count()
                .checked_sub(4)?;
            let chars: Vec<char> = translated.chars().collect();
            let end = (start + line.trim().len()).min(chars.len());
            Some((
                chars.get(start..end)?.iter().collect::<String>(),
                chars.get(start..)?.iter().collect::<String>(),
            ))
        });
    let (at, rest) = marked.unwrap_or_default();
    match reason {
        "unclosed group" => format!("missing closing ): `{pattern}`"),
        "unopened group" => format!("unexpected ): `{pattern}`"),
        "unclosed character class" => format!("missing closing ]: `{rest}`"),
        "repetition operator missing expression" => {
            format!("missing argument to repetition operator: `{at}`")
        }
        "incomplete escape sequence, reached end of pattern prematurely" => {
            "trailing backslash at end of expression: ``".into()
        }
        "unrecognized escape sequence" | "backreferences are not supported" => {
            format!("invalid escape sequence: `{at}`")
        }
        "invalid character class range, the start must be <= the end" => {
            format!("invalid character class range: `{at}`")
        }
        _ => reason.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_patterns_as_go_does() {
        for (pattern, text, found) in [
            (r#"{"a"#, r#"{"a":1}"#, true),
            ("a{,2}", "a{,2}", true),
            ("^a{2}$", "aa", true),
            ("^a{1,}$", "aaa", true),
            ("a{1", "a{1", true),
            (r"\Q{a}.\E", "{a}.", true),
            (r"\Q{a}.\E", "{a}x", false),
            (r"\Qa.", "a.", true),
            (r"\101", "A", true),
            (r"\0", "\0", true),
            (r"^[a&&b]$", "&", true),
            (r"^[a[b]$", "[", true),
            (r"^[]a]$", "]", true),
            (r"^[^]a]$", "]", false),
            (r"^[[:alpha:]]$", "b", true),
            (r"^[\d.]+$", "1.5", true),
            (r"\d", "\u{661}", false),
            (r"\p{Greek}", "λ", true),
            (r"\x{3bb}", "λ", true),
            (r"\<b\>", "<b>", true),
            ("a.b", "a\nb", false),
        ] {
            assert_eq!(compile(pattern).unwrap().is_match(text), found, "{pattern}");
        }
        assert!(matcher("a.b|c").unwrap().is_match("a\nb"));
        assert!(!matcher("a|c").unwrap().is_match("ab"));
        for (pattern, reason) in [
            ("a)(b", "unexpected ): `a)(b`"),
            ("(a", "missing closing ): `(a`"),
            ("a|*", "missing argument to repetition operator: `*`"),
            ("[a", "missing closing ]: `[a`"),
            (r"\1", r"invalid escape sequence: `\1`"),
        ] {
            let want = format!("error parsing regexp: {reason}");
            assert_eq!(matcher(pattern).unwrap_err(), want);
        }
    }
}
