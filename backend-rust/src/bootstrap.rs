use super::*;
use anyhow::{Context, ensure};
use std::{collections::HashSet, io::Read};

#[derive(Deserialize, Default)]
#[serde(default, deny_unknown_fields)]
struct File {
    organization: Organization,
    users: Vec<User>,
    projects: Vec<Project>,
}
#[derive(Deserialize, Default)]
#[serde(default, deny_unknown_fields)]
struct Organization {
    name: String,
    timezone: String,
}
#[derive(Deserialize, Default)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct User {
    email: String,
    name: String,
    role: String,
    password: String,
    password_hash: String,
}
#[derive(Deserialize, Default)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Project {
    name: String,
    framework: String,
    token: String,
    source_map_token: String,
}

fn empty(db: &Connection) -> rusqlite::Result<bool> {
    db.query_row(
        "SELECT NOT EXISTS(SELECT 1 FROM organizations) AND NOT EXISTS(SELECT 1 FROM users)",
        [],
        |r| r.get(0),
    )
}

impl File {
    /// Every problem of the file, so an operator fixes them in one go.
    fn validate(&mut self) -> anyhow::Result<()> {
        let mut problems = vec![];
        let mut check = |ok: bool, problem: String| {
            if !ok {
                problems.push(problem)
            }
        };
        let org = &mut self.organization;
        org.name = org.name.trim().into();
        check(
            (1..=100).contains(&org.name.chars().count()),
            "organization.name must be between 1 and 100 characters".into(),
        );
        org.timezone = org.timezone.trim().into();
        if org.timezone.is_empty() {
            org.timezone = "UTC".into()
        }
        check(
            org.timezone.parse::<chrono_tz::Tz>().is_ok(),
            "invalid organization.timezone".into(),
        );
        let mut emails = HashSet::new();
        let hash = regex::Regex::new(r"^\$2[aby]\$(0[4-9]|[12][0-9]|3[01])\$[./A-Za-z0-9]{53}$")?;
        check(
            self.users.iter().any(|u| u.role == "owner"),
            "users must include an owner".into(),
        );
        for (i, u) in self.users.iter_mut().enumerate() {
            u.email = u.email.trim().into();
            check(
                u.email.parse::<lettre::Address>().is_ok()
                    && u.email
                        .rsplit_once('@')
                        .is_some_and(|(_, d)| d.contains('.'))
                    && u.email.chars().count() <= 255,
                format!("invalid users[{i}].email"),
            );
            check(
                emails.insert(u.email.to_lowercase()),
                format!("duplicate users[{i}].email"),
            );
            u.name = u.name.trim().into();
            if u.name.is_empty() {
                u.name = u.email.split('@').next().unwrap_or_default().into()
            }
            check(
                u.name.chars().count() <= 255,
                format!("users[{i}].name is too long"),
            );
            check(
                matches!(u.role.as_str(), "owner" | "admin" | "user" | "readonly"),
                format!("invalid users[{i}].role"),
            );
            check(
                if u.password_hash.is_empty() {
                    (8..=72).contains(&u.password.len())
                } else {
                    u.password.is_empty() && hash.is_match(&u.password_hash)
                },
                format!("invalid users[{i}] password or passwordHash"),
            );
        }
        let mut names = HashSet::new();
        let mut tokens = HashSet::new();
        let valid = regex::Regex::new(r"^[A-Za-z0-9._~-]{16,64}$")?;
        for (i, p) in self.projects.iter_mut().enumerate() {
            p.name = p.name.trim().into();
            if p.framework.is_empty() {
                p.framework = "opentelemetry".into()
            }
            check(
                account::validate_name(&p.name).is_ok() && names.insert(p.name.to_lowercase()),
                format!("invalid or duplicate projects[{i}].name"),
            );
            check(
                account::FRAMEWORKS.split(", ").any(|s| s == p.framework),
                format!("invalid projects[{i}].framework"),
            );
            for token in [&p.token, &p.source_map_token] {
                check(
                    token.is_empty() || (valid.is_match(token) && tokens.insert(token)),
                    format!("invalid or duplicate token for projects[{i}]"),
                );
            }
        }
        ensure!(problems.is_empty(), "{}", problems.join("; "));
        Ok(())
    }
}
pub fn apply(app: &App) -> anyhow::Result<()> {
    let Some(path) = env::var("BOOTSTRAP_FILE").ok().filter(|s| !s.is_empty()) else {
        return Ok(());
    };
    let mut db = crate::unwind::connection(&app.main);
    if !empty(&db)? {
        monitoring::log(&format!(
            "Bootstrap: {path} was not applied, the database already has an organization or a user"
        ));
        return Ok(());
    }
    let mut data = Vec::new();
    std::fs::File::open(&path)
        .context("opening bootstrap file")?
        .take((1 << 20) + 1)
        .read_to_end(&mut data)?;
    ensure!(data.len() <= 1 << 20, "bootstrap file exceeds 1 MB");
    // A YAML diagnostic can contain passwords and tokens from the input.
    let mut file: File = serde_yaml_ng::from_slice(&data).map_err(|e| {
        anyhow::anyhow!(
            "invalid bootstrap file or unknown fields near line {}",
            e.location().map_or(1, |l| l.line())
        )
    })?;
    file.validate()?;
    for u in &mut file.users {
        if u.password_hash.is_empty() {
            u.password_hash = bcrypt::hash(&u.password, 12)?;
        }
    }
    let (users, projects) = (file.users.len(), file.projects.len());
    let tx = db.transaction()?;
    #[cfg(feature = "pgch")]
    tx.query_row("SELECT pg_advisory_xact_lock(824737010)", [], |_| Ok(()))?;
    if !empty(&tx)? {
        monitoring::log(&format!(
            "Bootstrap: {path} was not applied, another instance starting at the same time applied it"
        ));
        return Ok(());
    }
    let created_at = Utc::now();
    tx.execute(
        "INSERT INTO organizations(name,timezone,created_at) VALUES(?,?,?)",
        params![
            file.organization.name,
            file.organization.timezone,
            stamp(created_at)
        ],
    )?;
    let org = tx.last_insert_rowid();
    let mut owner = None;
    for u in file.users {
        tx.execute(
            "INSERT INTO users(email,name,password,created_at) VALUES(?,?,?,?)",
            params![u.email, u.name, u.password_hash, now()],
        )?;
        let id = tx.last_insert_rowid();
        tx.execute("INSERT INTO organization_users(user_id,organization_id,role,created_at) VALUES(?,?,?,?)",params![id,org,u.role,now()])?;
        if u.role == "owner" {
            owner.get_or_insert(ext::CreatedUser {
                id,
                email: u.email,
                name: u.name,
            });
        }
    }
    let owner = owner.context("missing owner")?;
    let owner_id = owner.id;
    ext::organization_created(
        &tx,
        ext::CreatedOrg {
            id: org,
            name: file.organization.name.clone(),
            timezone: file.organization.timezone.clone(),
            created_at,
        },
        owner,
        "",
    )
    .map_err(|e| {
        anyhow::anyhow!(
            "registering the bootstrap organization failed: {}",
            e.message()
        )
    })?;
    let mut generated = vec![];
    for p in file.projects {
        let id = account::insert_project(&tx, org, &p.name, &p.framework, owner_id, 422)
            .map_err(|_| anyhow::anyhow!("creating bootstrap project failed"))?;
        if p.token.is_empty() {
            let token: String =
                tx.query_row("SELECT token FROM projects WHERE id=?", [&id], |r| r.get(0))?;
            generated.push((p.name, token));
        } else {
            tx.execute(
                "UPDATE projects SET token=? WHERE id=?",
                params![p.token, id],
            )?;
        }
        if !p.source_map_token.is_empty() {
            tx.execute(
                "UPDATE projects SET source_map_token=? WHERE id=?",
                params![p.source_map_token, id],
            )?;
        }
    }
    tx.commit()?;
    for (name, token) in generated {
        monitoring::log_local(&format!(
            "Bootstrap: project {} was given the token {token}",
            sdk::doc::go_quote(&name)
        ));
    }
    monitoring::log(&format!(
        "Bootstrap: created organization {} with {} users and {} projects from {path}",
        sdk::doc::go_quote(&file.organization.name),
        users,
        projects
    ));
    Ok(())
}
