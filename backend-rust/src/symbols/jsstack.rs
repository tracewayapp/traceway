//! JavaScript stack traces of every engine in the one form source maps are looked up from.

use std::sync::LazyLock;

use regex::Regex;

#[derive(Default)]
struct Frame<'a> {
    function: &'a str,
    location: String,
}
type Parser = for<'a> fn(&'a str) -> Option<Frame<'a>>;

static LOCATION: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^.+:\d+:\d+$").unwrap());
static EVAL: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\(([^()]+:\d+:\d+)\)").unwrap());
static GECKO_EVAL: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(.*?) line (\d+) > (?:eval|Function)(?: line \d+ > (?:eval|Function))*:\d+:\d+$")
        .unwrap()
});

/// Rewrites V8 and Gecko/WebKit frames into one engine-independent form: the function, then its
/// location on a line of its own. What this prints decides an issue's hash.
pub fn canonicalize(trace: &str) -> String {
    let lines: Vec<&str> = trace.split('\n').collect();
    let Some(parse) = detect(&lines) else {
        return trace.to_owned();
    };
    let mut out = Vec::with_capacity(lines.len() * 2);
    let mut converted = false;
    for line in lines {
        let Some(mut frame) = parse(line) else {
            out.push(line.to_owned());
            continue;
        };
        if let Some(i) = frame.function.rfind('*') {
            frame.function = &frame.function[i + 1..];
            if frame.function.is_empty() {
                converted = true;
                continue;
            }
        }
        if frame.location.is_empty() {
            if !frame.function.is_empty() {
                out.push(format!("    {} [native code]", frame.function));
            }
            continue;
        }
        if !frame.function.is_empty() {
            out.push(format!("{}()", frame.function));
        }
        out.push(format!("    {}", frame.location));
        converted = true;
    }
    if converted {
        out.join("\n")
    } else {
        trace.to_owned()
    }
}

fn detect(lines: &[&str]) -> Option<Parser> {
    let (mut v8_frames, mut gecko_frames) = (0, 0);
    for line in lines {
        if v8(line).is_some_and(|f| !f.location.is_empty()) {
            v8_frames += 1;
        } else if gecko(line).is_some_and(|f| !f.location.is_empty()) {
            gecko_frames += 1;
        }
    }
    if v8_frames > 0 && v8_frames >= gecko_frames {
        Some(v8)
    } else if gecko_frames > 0 {
        Some(gecko)
    } else {
        None
    }
}

fn v8(line: &str) -> Option<Frame<'_>> {
    let s = line.trim().strip_prefix("at ")?.trim();
    let s = s.strip_prefix("async ").unwrap_or(s);
    let s = s.strip_prefix("new ").unwrap_or(s);
    let paren = s
        .strip_suffix(')')
        .and_then(|_| s.find(" ("))
        .map(|i| (&s[..i], &s[i + 2..s.len() - 1]));
    let Some((mut name, paren)) = paren else {
        return LOCATION.is_match(s).then(|| Frame {
            function: "",
            location: s.to_owned(),
        });
    };
    if let Some(i) = name.find(" [as ") {
        name = &name[..i];
    }
    let location = if paren.starts_with("eval at ") {
        EVAL.captures(paren)
            .map(|c| c[1].to_owned())
            .unwrap_or_default()
    } else if LOCATION.is_match(paren) {
        paren.to_owned()
    } else {
        String::new()
    };
    Some(Frame {
        function: name,
        location,
    })
}

fn gecko(line: &str) -> Option<Frame<'_>> {
    let s = line.trim();
    let i = s.rfind('@')?;
    let (name, location) = (&s[..i], &s[i + 1..]);
    if location == "[native code]" {
        return Some(Frame {
            function: name,
            location: String::new(),
        });
    }
    if !LOCATION.is_match(location) {
        return None;
    }
    let location = match GECKO_EVAL.captures(location) {
        Some(c) => format!("{}:{}:1", &c[1], &c[2]),
        None => location.to_owned(),
    };
    Some(Frame {
        function: name,
        location,
    })
}

#[cfg(test)]
mod tests {
    use super::canonicalize;

    #[test]
    fn frames_of_every_engine_read_alike() {
        let cases = [
            (
                "Error: boom\n    at handler (https://x.io/app.js:10:5)\n    at https://x.io/app.js:20:7",
                "Error: boom\nhandler()\n    https://x.io/app.js:10:5\n    https://x.io/app.js:20:7",
            ),
            (
                "Error: boom\n    at async Promise.all (index 0)\n    at new Foo [as bar] (https://x.io/a.js:1:2)",
                "Error: boom\n    Promise.all [native code]\nFoo()\n    https://x.io/a.js:1:2",
            ),
            (
                "handle@https://x.io/app.js:3:4\nasync*load@https://x.io/app.js:5:6\nasync*@https://x.io/app.js:7:8\nforEach@[native code]",
                "handle()\n    https://x.io/app.js:3:4\nload()\n    https://x.io/app.js:5:6\n    forEach [native code]",
            ),
            (
                "@https://x.io/a.js line 2 > eval:1:3",
                "    https://x.io/a.js:2:1",
            ),
            (
                "    at eval (eval at run (https://x.io/a.js:4:9), <anonymous>:1:1)",
                "eval()\n    https://x.io/a.js:4:9",
            ),
            ("no frames here", "no frames here"),
        ];
        for (input, want) in cases {
            assert_eq!(canonicalize(input), want, "{input}");
        }
    }
}
