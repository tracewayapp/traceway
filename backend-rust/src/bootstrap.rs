//! `BOOTSTRAP_FILE`: the organization, users and projects an operator wants on an instance that starts
//! for the first time.

use std::{collections::HashSet, env, fs::File, io::Read, ops::RangeInclusive, sync::LazyLock};

use anyhow::{Context, anyhow, ensure};
use chrono::Utc;
use regex::Regex;
use rusqlite::params;
use serde::Deserialize;

use crate::{
    Connection,
    account::projects::{self, Framework},
    app::App,
    auth::password,
    ext,
    members::OrgRole,
    monitoring, now, stamp, unwind,
};

const MAX_BYTES: u64 = 1 << 20;

#[derive(Default, Deserialize)]
#[serde(default, deny_unknown_fields)]
struct Bootstrap {
    organization: Organization,
    users: Vec<User>,
    projects: Vec<Project>,
}

#[derive(Default, Deserialize)]
#[serde(default, deny_unknown_fields)]
struct Organization {
    name: String,
    timezone: String,
}

#[derive(Default, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct User {
    email: String,
    name: String,
    role: String,
    password: String,
    password_hash: String,
}

#[derive(Default, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Project {
    name: String,
    framework: String,
    token: String,
    source_map_token: String,
}

/// A database without an organization or a user.
fn is_new(db: &Connection) -> rusqlite::Result<bool> {
    db.query_row(
        "SELECT NOT EXISTS(SELECT 1 FROM organizations) AND NOT EXISTS(SELECT 1 FROM users)",
        [],
        |row| row.get(0),
    )
}

pub fn apply(app: &App) -> anyhow::Result<()> {
    let Some(path) = env::var("BOOTSTRAP_FILE")
        .ok()
        .filter(|path| !path.is_empty())
    else {
        return Ok(());
    };
    let mut db = unwind::connection(&app.main);
    if !is_new(&db)? {
        monitoring::log(&format!(
            "Bootstrap: {path} was not applied, the database already has an organization or a user"
        ));
        return Ok(());
    }
    let mut bootstrap = Bootstrap::read(&path)?;
    bootstrap.tidy();
    let problems = bootstrap.problems();
    ensure!(problems.is_empty(), "{}", problems.join("; "));
    for user in &mut bootstrap.users {
        if user.password_hash.is_empty() {
            user.password_hash = password::hash(&user.password).map_err(|_| {
                anyhow!("the password of a user in the bootstrap file cannot be hashed")
            })?;
        }
    }

    let tx = db.transaction()?;
    #[cfg(feature = "pgch")]
    tx.query_row("SELECT pg_advisory_xact_lock(824737010)", [], |_| Ok(()))?;
    if !is_new(&tx)? {
        monitoring::log(&format!(
            "Bootstrap: {path} was not applied, another instance starting at the same time applied it"
        ));
        return Ok(());
    }
    let generated = bootstrap.create(&tx)?;
    tx.commit()?;
    for (name, token) in generated {
        monitoring::log_local(&format!(
            "Bootstrap: project {name:?} was given the token {token}"
        ));
    }
    monitoring::log(&format!(
        "Bootstrap: created organization {:?} with {} users and {} projects from {path}",
        bootstrap.organization.name,
        bootstrap.users.len(),
        bootstrap.projects.len()
    ));
    Ok(())
}

impl Bootstrap {
    fn read(path: &str) -> anyhow::Result<Self> {
        let mut text = Vec::new();
        File::open(path)
            .context("opening bootstrap file")?
            .take(MAX_BYTES + 1)
            .read_to_end(&mut text)?;
        ensure!(
            text.len() as u64 <= MAX_BYTES,
            "bootstrap file exceeds 1 MB"
        );
        // What the parser says may quote a password or a token.
        serde_yaml_ng::from_slice(&text).map_err(|error| {
            anyhow!(
                "invalid bootstrap file or unknown fields near line {}",
                error.location().map_or(1, |location| location.line())
            )
        })
    }

    /// Trims what people write around names, and fills in what they may leave out.
    fn tidy(&mut self) {
        trim(&mut self.organization.name);
        trim(&mut self.organization.timezone);
        if self.organization.timezone.is_empty() {
            self.organization.timezone = "UTC".into();
        }
        for user in &mut self.users {
            trim(&mut user.email);
            trim(&mut user.name);
            if user.name.is_empty() {
                user.name = user.email.split('@').next().unwrap_or_default().into();
            }
        }
        for project in &mut self.projects {
            trim(&mut project.name);
            if project.framework.is_empty() {
                project.framework = "opentelemetry".into();
            }
        }
    }

    /// Everything that is wrong, so that an operator can correct it in one go.
    fn problems(&self) -> Vec<String> {
        let mut problems = Vec::new();
        let mut check = |ok: bool, problem: String| {
            if !ok {
                problems.push(problem);
            }
        };
        check(
            has_length(&self.organization.name, 1..=100),
            "organization.name must be between 1 and 100 characters".into(),
        );
        check(
            self.organization.timezone.parse::<chrono_tz::Tz>().is_ok(),
            "invalid organization.timezone".into(),
        );
        check(
            self.users.iter().any(|user| user.role == "owner"),
            "users must include an owner".into(),
        );
        let mut emails = HashSet::new();
        for (i, user) in self.users.iter().enumerate() {
            check(
                password::is_email(&user.email) && has_length(&user.email, 0..=255),
                format!("invalid users[{i}].email"),
            );
            check(
                emails.insert(user.email.to_lowercase()),
                format!("duplicate users[{i}].email"),
            );
            check(
                has_length(&user.name, 0..=255),
                format!("users[{i}].name is too long"),
            );
            check(
                OrgRole::parse(&user.role).is_some(),
                format!("invalid users[{i}].role"),
            );
            check(
                user.has_password(),
                format!("invalid users[{i}] password or passwordHash"),
            );
        }
        let (mut names, mut tokens) = (HashSet::new(), HashSet::new());
        for (i, project) in self.projects.iter().enumerate() {
            check(
                projects::check_name(&project.name).is_ok()
                    && names.insert(project.name.to_lowercase()),
                format!("invalid or duplicate projects[{i}].name"),
            );
            check(
                Framework::parse(&project.framework).is_ok(),
                format!("invalid projects[{i}].framework"),
            );
            for token in [&project.token, &project.source_map_token] {
                check(
                    token.is_empty() || is_token(token) && tokens.insert(token),
                    format!("invalid or duplicate token for projects[{i}]"),
                );
            }
        }
        problems
    }

    /// Creates everything, and returns the projects that got a token nobody chose, with it.
    fn create(&self, tx: &Connection) -> anyhow::Result<Vec<(&str, String)>> {
        let created_at = Utc::now();
        tx.execute(
            "INSERT INTO organizations(name,timezone,created_at) VALUES(?,?,?)",
            params![
                self.organization.name,
                self.organization.timezone,
                stamp(created_at)
            ],
        )?;
        let organization = tx.last_insert_rowid();
        let mut owner = None;
        for user in &self.users {
            let id = user.create(tx, organization)?;
            if user.role == "owner" {
                owner.get_or_insert(ext::CreatedUser {
                    id,
                    email: user.email.clone(),
                    name: user.name.clone(),
                });
            }
        }
        let owner = owner.context("missing owner")?;
        let creator = owner.id;
        let created = ext::CreatedOrg {
            id: organization,
            name: self.organization.name.clone(),
            timezone: self.organization.timezone.clone(),
            created_at,
        };
        ext::organization_created(tx, created, owner, "").map_err(|error| {
            anyhow!(
                "registering the bootstrap organization failed: {}",
                error.message()
            )
        })?;
        let mut generated = Vec::new();
        for project in &self.projects {
            let id = project
                .create(tx, organization, creator)
                .context("creating a bootstrap project failed")?;
            if project.token.is_empty() {
                let token =
                    tx.query_row("SELECT token FROM projects WHERE id=?", [&id], |row| {
                        row.get(0)
                    })?;
                generated.push((project.name.as_str(), token));
            }
        }
        Ok(generated)
    }
}

fn trim(text: &mut String) {
    *text = text.trim().to_owned();
}

fn has_length(text: &str, length: RangeInclusive<usize>) -> bool {
    length.contains(&text.chars().count())
}

fn is_token(text: &str) -> bool {
    (16..=64).contains(&text.len())
        && text
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._~-".contains(&b))
}

fn is_bcrypt(text: &str) -> bool {
    static BCRYPT: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^\$2[aby]\$(0[4-9]|[12][0-9]|3[01])\$[./A-Za-z0-9]{53}$")
            .expect("a valid pattern")
    });
    BCRYPT.is_match(text)
}

impl User {
    fn has_password(&self) -> bool {
        if self.password_hash.is_empty() {
            password::is_acceptable(&self.password)
        } else {
            self.password.is_empty() && is_bcrypt(&self.password_hash)
        }
    }

    fn create(&self, tx: &Connection, organization: i64) -> rusqlite::Result<i64> {
        tx.execute(
            "INSERT INTO users(email,name,password,created_at) VALUES(?,?,?,?)",
            params![self.email, self.name, self.password_hash, now()],
        )?;
        let id = tx.last_insert_rowid();
        tx.execute(
            "INSERT INTO organization_users(user_id,organization_id,role,created_at)
             VALUES(?,?,?,?)",
            params![id, organization, self.role, now()],
        )?;
        Ok(id)
    }
}

impl Project {
    fn create(&self, tx: &Connection, organization: i64, creator: i64) -> crate::Result<String> {
        let framework = Framework::parse(&self.framework)?;
        let id = projects::insert(tx, organization, &self.name, framework, creator)?;
        for (column, token) in [
            ("token", &self.token),
            ("source_map_token", &self.source_map_token),
        ] {
            if !token.is_empty() {
                tx.execute(
                    &format!("UPDATE projects SET {column}=? WHERE id=?"),
                    params![token, id],
                )?;
            }
        }
        Ok(id)
    }
}
