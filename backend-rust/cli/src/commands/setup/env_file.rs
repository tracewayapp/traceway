//! Puts credentials into the files that an app reads its environment from.
use serde::Serialize;
use std::{
    fs,
    io::{self, Write},
    os::unix::fs::PermissionsExt,
    path::Path,
};

/// What had to be done for an assignment to be in the file, from the least to the most.
#[derive(Clone, Copy, Debug, Default, Eq, Ord, PartialEq, PartialOrd, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Outcome {
    #[default]
    Unchanged,
    Updated,
    Added,
    Created,
}

pub struct Assignment {
    pub key: String,
    pub value: String,
    /// Whether a file that does not name the key can do without.
    pub optional: bool,
}

/// Makes every assignment, and tells for each what that took: nothing for an optional one that is
/// left out.
pub fn write(path: &Path, assignments: &[Assignment]) -> io::Result<Vec<Option<Outcome>>> {
    let old = match fs::read_to_string(path) {
        Ok(text) => Some(text),
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        Err(e) => return Err(e),
    };
    let xcconfig = path
        .extension()
        .is_some_and(|extension| extension.eq_ignore_ascii_case("xcconfig"));
    let properties = path
        .extension()
        .is_some_and(|extension| extension.eq_ignore_ascii_case("properties"));
    let mut text = old.clone().unwrap_or_default();
    let mut exists = old.is_some();
    let mut outcomes = vec![];
    for assignment in assignments {
        if assignment.value.contains(['\n', '\r', '\0']) {
            let message = format!("the value of {} is not a single line", assignment.key);
            return Err(io::Error::new(io::ErrorKind::InvalidInput, message));
        }
        let value = match xcconfig {
            // `//` starts a comment there.
            true => assignment.value.replace("//", "/$()/"),
            false => assignment.value.clone(),
        };
        let edited = match assign(&text, &assignment.key, &value, properties) {
            Some(edited) if edited == text => {
                outcomes.push(Some(Outcome::Unchanged));
                continue;
            }
            Some(edited) => {
                outcomes.push(Some(Outcome::Updated));
                edited
            }
            None if assignment.optional => {
                outcomes.push(None);
                continue;
            }
            None => {
                let outcome = if exists {
                    Outcome::Added
                } else {
                    Outcome::Created
                };
                outcomes.push(Some(outcome));
                append(&text, &assignment.key, &value)
            }
        };
        text = edited;
        exists = true;
    }
    if old.as_ref() != Some(&text) {
        replace(path, &text, old.is_some())?;
    }
    Ok(outcomes)
}

/// Replaces the value in every line that sets the key, if there is one.
fn assign(text: &str, key: &str, value: &str, properties: bool) -> Option<String> {
    let mut found = false;
    let lines = text
        .split_inclusive('\n')
        .map(|line| match prefix(line, key, properties) {
            Some(prefix) => {
                found = true;
                let end = &line[line.trim_end_matches(['\n', '\r']).len()..];
                format!("{prefix}{key}={value}{end}")
            }
            None => line.to_owned(),
        });
    let edited = lines.collect();
    found.then_some(edited)
}

/// What is in front of the key in a line that sets it, such as `export `.
fn prefix<'a>(line: &'a str, key: &str, properties: bool) -> Option<&'a str> {
    let mut rest = line.trim_start();
    if !properties
        && let Some(tail) = rest.strip_prefix("export")
        && tail.starts_with(char::is_whitespace)
    {
        rest = tail.trim_start();
    }
    let after = rest.strip_prefix(key)?;
    let sets = if properties {
        after.starts_with(['=', ':'])
            || after.starts_with([' ', '\t'])
                && after
                    .trim_start_matches([' ', '\t'])
                    .starts_with(['=', ':'])
            || after.starts_with([' ', '\t'])
                && !after.trim_start_matches([' ', '\t', '\r', '\n']).is_empty()
    } else {
        after.trim_start().starts_with('=')
    };
    sets.then(|| &line[..line.len() - rest.len()])
}

fn append(text: &str, key: &str, value: &str) -> String {
    let end = if text.contains("\r\n") { "\r\n" } else { "\n" };
    let gap = match text.is_empty() || text.ends_with('\n') {
        true => "",
        false => end,
    };
    format!("{text}{gap}{key}={value}{end}")
}

/// Replaces the file in one step. A new one is readable by its owner alone.
fn replace(path: &Path, text: &str, exists: bool) -> io::Result<()> {
    let folder = path.parent().unwrap_or(Path::new("."));
    fs::create_dir_all(folder)?;
    let permissions = match exists {
        true => fs::metadata(path)?.permissions(),
        false => fs::Permissions::from_mode(0o600),
    };
    let mut file = tempfile::NamedTempFile::new_in(folder)?;
    file.write_all(text.as_bytes())?;
    file.as_file().set_permissions(permissions)?;
    file.persist(path)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn edits_in_place() {
        let text = "# A=1\nexport A = old\r\nAB=2\n  A=x";
        assert_eq!(
            assign(text, "A", "new", false).unwrap(),
            "# A=1\nexport A=new\r\nAB=2\n  A=new"
        );
        assert_eq!(assign(text, "B", "new", false), None);
        assert_eq!(
            assign("a.b: old\nc.d value\n", "a.b", "new", true).unwrap(),
            "a.b=new\nc.d value\n"
        );
        assert_eq!(
            assign("a.b: old\nc.d value\n", "c.d", "new", true).unwrap(),
            "a.b: old\nc.d=new\n"
        );
        assert_eq!(append("A=1", "B", "2"), "A=1\nB=2\n");
        assert_eq!(append("A=1\r\n", "B", "2"), "A=1\r\nB=2\r\n");
    }

    #[test]
    fn reports_what_it_did() {
        let folder = tempfile::tempdir().unwrap();
        let path = folder.path().join("app/Config.xcconfig");
        let assignment = |key: &str, value: &str, optional| Assignment {
            key: key.into(),
            value: value.into(),
            optional,
        };
        let both = [
            assignment("TOKEN", "a", false),
            assignment("URL", "https://b", true),
        ];
        assert_eq!(write(&path, &both).unwrap(), [Some(Outcome::Created), None]);
        let url = [assignment("URL", "https://b", false)];
        assert_eq!(write(&path, &url).unwrap(), [Some(Outcome::Added)]);
        let text = "TOKEN=a\nURL=https:/$()/b\n";
        assert_eq!(fs::read_to_string(&path).unwrap(), text);
        assert_eq!(write(&path, &both).unwrap(), [Some(Outcome::Unchanged); 2]);
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
    }
}
