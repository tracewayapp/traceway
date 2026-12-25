//! Flags that can be repeated and take a list as well: `--tag a --tag b,c`. A list is one CSV
//! record, so that a value can hold a comma: `--tag '"disk, full",db'`.

/// Checks one use of such a flag, as a parser for clap.
pub fn list(text: &str) -> Result<String, &'static str> {
    split(text).map(|_| text.to_owned())
}

/// Every value of a flag whose uses [`list`] has checked.
pub fn values(uses: &[String]) -> Vec<String> {
    let lists = uses.iter().filter_map(|text| split(text).ok());
    lists.flatten().collect()
}

fn split(text: &str) -> Result<Vec<String>, &'static str> {
    if text.is_empty() {
        return Ok(vec![]);
    }
    let mut rest = text;
    let mut values = vec![];
    loop {
        let (value, tail) = match rest.strip_prefix('"') {
            Some(quoted) => unquote(quoted)?,
            None => {
                let (value, tail) = rest.split_at(rest.find([',', '\n']).unwrap_or(rest.len()));
                if value.contains('"') {
                    return Err("a value with a quote in it must be quoted");
                }
                (value.trim_end_matches('\r').to_owned(), tail)
            }
        };
        values.push(value);
        match tail.strip_prefix(',') {
            Some(next) => rest = next,
            None if tail.is_empty() || tail.trim_start_matches('\r').starts_with('\n') => {
                return Ok(values);
            }
            None => return Err("text after a quoted value"),
        }
    }
}

/// Reads a quoted value up to its closing quote, and returns what follows that.
fn unquote(mut rest: &str) -> Result<(String, &str), &'static str> {
    let mut value = String::new();
    loop {
        let (text, tail) = rest.split_once('"').ok_or("a quote is not closed")?;
        value += text;
        let Some(next) = tail.strip_prefix('"') else {
            return Ok((value, tail));
        };
        value.push('"');
        rest = next;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_a_record() {
        for (text, expected) in [
            ("", vec![]),
            ("a", vec!["a"]),
            ("a,b", vec!["a", "b"]),
            ("a,", vec!["a", ""]),
            (r#""disk, full",db"#, vec!["disk, full", "db"]),
            (r#""say ""hi""""#, vec![r#"say "hi""#]),
            ("a=1\r\n", vec!["a=1"]),
        ] {
            assert_eq!(split(text).unwrap(), expected, "{text}");
        }
        for text in [r#"a"b"#, r#""a"#, r#""a"x"#] {
            assert!(split(text).is_err(), "{text}");
        }
    }

    #[test]
    fn collects_every_use() {
        assert_eq!(values(&["a,b".into(), "c".into()]), ["a", "b", "c"]);
    }
}
