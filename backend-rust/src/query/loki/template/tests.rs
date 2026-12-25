use std::collections::BTreeMap;

use super::Template;
use crate::query::loki::line::Line;

fn line() -> Line {
    let mut line = Line {
        at: 1_700_000_000_000_000_000,
        body: "a line".into(),
        labels: BTreeMap::new(),
        value: 0.,
    };
    for (name, value) in [
        ("v", "héllño"),
        ("n", "10"),
        ("zero", "0"),
        ("msg", "a界🚀"),
    ] {
        line.set(name, value.into());
    }
    line
}

fn render(text: &str) -> Result<String, String> {
    Template::parse(text)?.render(&line())
}

#[test]
fn renders() {
    for (template, wanted) in [
        ("plain", "plain"),
        ("{{.v}} {{__line__}}", "héllño a line"),
        ("{{ .missing }}", ""),
        ("a {{- /* gone */ -}} b", "ab"),
        ("a {{- .n -}} b", "a10b"),
        ("{{.v | ToUpper | trunc 2}}", "HÉ"),
        (
            "{{ if .missing }}a{{ else if eq .n \"10\" }}b{{ else }}c{{ end }}",
            "b",
        ),
        (
            "{{ if .zero }}set{{ end }}{{ if not .missing }} unset{{ end }}",
            "set unset",
        ),
        ("{{ if gt .n 9 }}more{{ end }}", "more"),
        ("{{ if and .n (gt (len .v) 3) }}both{{ end }}", "both"),
        ("{{ default \"none\" .missing }}", "none"),
        (
            "{{ printf \"%-4s|%04d|%.2f|%q\" .n .n .n .n }}",
            "10  |0010|10.00|\"10\"",
        ),
        ("{{ add .n 1 }} {{ divf .n 4 }} {{ div .n 0 }}", "11 2.5 0"),
        (
            "{{ __timestamp__ | date \"2006-01-02 15:04\" }}",
            "2023-11-14 22:13",
        ),
        (
            "{{ toDate \"2006-01-02\" \"2024-02-03\" | unixEpoch }}",
            "1706918400",
        ),
        (
            "{{ toDate \"2006-01-02\" \"x\" }}",
            "0001-01-01T00:00:00+00:00",
        ),
        ("{{ regexReplaceAll \"(l+)\" .v \"<$1>\" }}", "hé<ll>ño"),
        ("{{ Replace \"aaa\" \"a\" \"b\" 2 }}", "bba"),
        ("{{ print .n \"-\" .n }}", "10-10"),
        ("{{ b64dec \"aGk=\" }}{{ urlencode \"a b*\" }}", "hia+b%2A"),
        ("{{ indent 2 \"a\\nb\" }}", "  a\n  b"),
        ("{{ alignRight 3 .v }}|{{ alignLeft 4 .n }}|", "lño|10  |"),
    ] {
        assert_eq!(render(template).as_deref(), Ok(wanted), "{template}");
    }
}

#[test]
fn counts_characters() {
    for (template, wanted) in [
        ("{{trunc 0 .v}}", ""),
        ("{{trunc -2 .v}}", "ño"),
        ("{{trunc -99 .v}}", "héllño"),
        ("{{trunc -1 \"\"}}", ""),
        ("{{.msg | substr 1 3}}", "界🚀"),
        ("{{substr 4 -1 .v}}", "ño"),
        ("{{substr -1 2 .v}}", "hé"),
        ("{{substr -1 -1 .v}}", ""),
        ("{{substr 4 99 .v}}", "ño"),
        ("{{substr 3 2 .v}}", ""),
        ("{{substr 7 -1 .v}}", ""),
    ] {
        assert_eq!(render(template).as_deref(), Ok(wanted), "{template}");
    }
}

#[test]
fn refusals_say_where() {
    for (template, wanted) in [
        ("{{", "line 1: unclosed action"),
        ("a\n{{ .x\n", "line 3: unclosed action"),
        (
            "{{ nope .x }}",
            "line 1: there is no template function \"nope\"",
        ),
        ("{{ (.x }}", "line 1: a parenthesis is not closed"),
        ("{{ .x) }}", "line 1: a parenthesis closes nothing"),
        ("{{/* a", "line 1: unclosed comment"),
        ("{{ \"a }}", "line 1: unterminated string"),
        ("{{ 1x }}", "line 1: unexpected \"1x\""),
        ("{{ range .x }}{{ end }}", "line 1: range is not supported"),
        ("{{ if .x }}", "line 1: an if has no end"),
        ("{{ end }}", "line 1: end without an if"),
        ("{{ $x := 1 }}", "line 1: variables are not supported"),
        ("{{ .x .y }}", "line 1: only a function takes arguments"),
    ] {
        assert_eq!(Template::parse(template).unwrap_err(), wanted, "{template}");
    }
    let deep = format!("{{{{ {}.x{} }}}}", "(".repeat(5000), ")".repeat(5000));
    assert!(Template::parse(&deep).is_err());
}

#[test]
fn output_is_bounded() {
    for template in [
        "{{ repeat 1000 (repeat 100 .v) }}",
        "{{ printf \"%1001d\" 1 }}",
        "{{ add 9223372036854775807 1 }}",
        "{{ unixToTime \"12\" }}",
        "{{ Replace \"a\" }}",
    ] {
        assert!(render(template).is_err(), "{template}");
    }
}
