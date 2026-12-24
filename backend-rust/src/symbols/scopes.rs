//! Where each function of a JavaScript bundle starts, ends and is named, which is what turns a
//! frame's position into the name of the function around it. The scan that finds them is one file,
//! shared with the Go server.

#[path = "../../../backend/app/symbolicator/sourcemap/scopes/oxc-shim/src/scopes.rs"]
mod scan;

/// Where the innermost function changes, and where the bundle names the new one.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Transition {
    pub line: u32,
    pub col: u32,
    pub name: Option<(u32, u32)>,
}

/// The transitions of a bundle in lines and UTF-16 columns, as a source map counts them.
pub fn transitions(src: &str) -> Vec<Transition> {
    let scopes = scan::scan(src).unwrap_or_default();
    let mut offsets: Vec<u32> = scopes
        .iter()
        .flat_map(|s| [s.start, s.end, s.name])
        .collect();
    offsets.sort_unstable();
    offsets.dedup();
    let mut places = Vec::with_capacity(offsets.len());
    let (mut line, mut col) = (0, 0);
    for (i, c) in src.char_indices() {
        if places.len() == offsets.len() {
            break;
        }
        if offsets[places.len()] as usize == i {
            places.push((line, col))
        }
        if c == '\n' {
            line += 1;
            col = 0
        } else {
            col += c.len_utf16() as u32
        }
    }
    places.resize(offsets.len(), (line, col));
    let place = |offset: u32| {
        offsets
            .binary_search(&offset)
            .map_or((line, col), |i| places[i])
    };
    let mut events = Vec::with_capacity(scopes.len() * 2);
    for (i, scope) in scopes.iter().enumerate() {
        let (start, end) = (place(scope.start), place(scope.end));
        if start < end {
            events.push((start, true, i));
            events.push((end, false, i));
        }
    }
    // Of functions that end together the innermost ends first, which finds it on top of the stack.
    events.sort_unstable_by_key(|&(at, start, i)| {
        (at, start, if start { i } else { usize::MAX - i })
    });
    let mut out: Vec<Transition> = vec![];
    let mut open: Vec<usize> = vec![];
    for (n, &(at, start, scope)) in events.iter().enumerate() {
        if start {
            open.push(scope)
        } else if let Some(i) = open.iter().rposition(|s| *s == scope) {
            open.remove(i);
        }
        if events.get(n + 1).is_some_and(|next| next.0 == at) {
            continue;
        }
        let name = open.last().map(|i| place(scopes[*i].name));
        if out.last().is_none_or(|last| last.name != name) {
            out.push(Transition {
                line: at.0,
                col: at.1,
                name,
            })
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::{scan, transitions};

    // The Go server reads the same list (scopes/scan_test.go), which keeps the two scans in step.
    #[test]
    fn finds_the_functions_both_servers_agree_on() {
        let list: Vec<(String, Option<Vec<[u32; 3]>>)> = serde_json::from_str(include_str!(
            "../../../backend/app/symbolicator/sourcemap/scopes/testdata/scopes.json"
        ))
        .unwrap();
        for (src, want) in list {
            let got = scan::scan(&src)
                .map(|found| found.iter().map(|s| [s.start, s.end, s.name]).collect());
            assert_eq!(got, want, "{src}");
        }
    }

    #[test]
    fn refuses_what_nests_too_deep() {
        let nested = |n: usize| "(".repeat(n) + "1" + &")".repeat(n);
        assert!(scan::scan(&nested(9_999)).is_some());
        assert!(scan::scan(&nested(10_000)).is_none());
        assert!(transitions(&nested(3_000_000)).is_empty());
        assert!(transitions(&("x=>".repeat(10_000) + "1")).is_empty());
        assert!(transitions(&"{for}".repeat(220_000)).is_empty());
        assert!(transitions(&"try;".repeat(1_100_000)).is_empty());
    }
}
