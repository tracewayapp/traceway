//! Regular expressions in RE2 syntax, which is what the query languages and Grafana document. The
//! regex crate reads a few of its constructs differently or not at all.

use regex::{Regex, RegexBuilder};

const MAX_REGEX_SIZE: usize = 1 << 20;

fn build(source: &str, original: &str) -> Result<Regex, String> {
    RegexBuilder::new(source)
        .size_limit(MAX_REGEX_SIZE)
        .dfa_size_limit(MAX_REGEX_SIZE)
        .build()
        .map_err(|e| refusal(original, &e))
}

pub(crate) fn compile(pattern: &str) -> Result<Regex, String> {
    build(&translate(pattern), pattern)
}

/// As a label matcher: anchored at both ends, and a dot matches a newline too.
pub(crate) fn matcher(pattern: &str) -> Result<Regex, String> {
    // On its own first, so that a pattern cannot close the group around it.
    compile(pattern)?;
    let anchored = format!("^(?s:{})$", translate(pattern));
    build(&anchored, pattern)
}

fn refusal(pattern: &str, error: &regex::Error) -> String {
    // The last line names the problem. Those before it point into the translated pattern, which
    // nobody wrote.
    let message = error.to_string();
    let reason = message.lines().last().unwrap_or_default();
    let reason = reason.strip_prefix("error: ").unwrap_or(reason);
    format!("invalid regular expression {pattern:?}: {reason}")
}

/// Rewrites what RE2 reads literally (a brace that starts no repetition, a bracket inside a class),
/// `\Q..\E`, octal escapes, and `\d`, `\w`, `\s` and `\b`, which know ASCII only.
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

#[cfg(test)]
mod tests {
    use super::{compile, matcher};

    #[test]
    fn reads_re2_syntax() {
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
            ("a)(b", "unopened group"),
            ("(a", "unclosed group"),
            ("a|*", "repetition operator missing expression"),
            ("[a", "unclosed character class"),
        ] {
            let want = format!("invalid regular expression {pattern:?}: {reason}");
            assert_eq!(matcher(pattern).unwrap_err(), want);
        }
        assert!(compile(r"\1").is_err());
    }
}
