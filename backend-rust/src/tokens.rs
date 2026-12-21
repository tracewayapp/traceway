use super::*;

const PATH: &str = "personal-access-tokens";

#[derive(Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
struct Create {
    name: String,
    scope: String,
    expires_in_days: Option<i64>,
}

pub fn create(app: &App, c: &Call, user: &auth::Identity) -> Result {
    let q: Create = parse(&c.body)?;
    let name = q.name.trim();
    if name.is_empty() {
        return Err(validation("Name is required"));
    }
    if name.chars().count() > 100 {
        return Err(validation("Name must be 100 characters or fewer"));
    }
    if q.expires_in_days.is_some_and(|d| !(1..=3650).contains(&d)) {
        return Err(validation("Expiry must be between 1 and 3650 days"));
    }
    let (scope, tag) = match q.scope.trim() {
        "" | "read" | "traceway:read" => ("traceway:read", "twp_"),
        "write" | "traceway:write" => {
            if user.kind != "session" {
                return Err(err(
                    403,
                    "The CLI, MCP clients and personal access tokens can create read tokens only. Create a write token in the dashboard under Account > Personal Access Tokens.",
                ));
            }
            if q.expires_in_days.is_none_or(|d| d > 90) {
                return Err(validation("Write tokens must expire within 90 days"));
            }
            ("traceway:write", "tww_")
        }
        _ => return Err(validation("Access must be read or write")),
    };
    let token = auth::opaque(tag);
    let prefix = &token[..12];
    let id = Uuid::new_v4().to_string();
    let created = Utc::now();
    let expires = q
        .expires_in_days
        .map(|d| stamp(created + chrono::Duration::days(d)));
    app.db()?.execute(
        "INSERT INTO personal_access_tokens
        (id,token_hash,prefix,user_id,name,scope,revoked,expires_at,created_at)
        VALUES(?,?,?,?,?,?,false,?,?)",
        params![
            id,
            auth::hash(&token),
            prefix,
            user.id,
            name,
            scope,
            expires,
            stamp(created)
        ],
    )?;
    Ok(
        json!({"id":id,"name":name,"prefix":prefix,"token":token,"scope":scope,"createdAt":created,"expiresAt":expires}),
    )
}

pub fn list(app: &App, user: i64) -> Result {
    let rows=app.read()?.prepare_cached("SELECT id,prefix,name,scope,last_used_at,expires_at,created_at
        FROM personal_access_tokens WHERE user_id=? AND revoked=false ORDER BY created_at DESC")?
        .query_map([user],|r|Ok(json!({
            "id":r.get::<_,String>(0)?,"prefix":r.get::<_,String>(1)?,"name":r.get::<_,String>(2)?,
            "scope":r.get::<_,String>(3)?,"lastUsedAt":r.get::<_,Option<String>>(4)?.map(display_date),
            "expiresAt":r.get::<_,Option<String>>(5)?.map(display_date),"createdAt":display_date(r.get(6)?)
        })))?.collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Value::Array(rows))
}

pub fn connections(app: &App, user: i64) -> Result {
    let mut seen = std::collections::HashSet::new();
    let mut rows = vec![];
    for row in app
        .read()?
        .prepare_cached(
            "SELECT rt.family_id,rt.client_id,COALESCE(oc.name,''),rt.scope,rt.created_at
            FROM refresh_tokens rt LEFT JOIN oauth_clients oc ON oc.id=rt.client_id
            WHERE rt.user_id=? AND rt.revoked=false AND rt.used=false AND rt.expires_at>?
            ORDER BY rt.created_at DESC",
        )?
        .query_map(params![user, now()], |r| {
            Ok((
                r.get::<_, String>(0)?,
                json!({"id":r.get::<_,String>(0)?,"clientId":r.get::<_,String>(1)?,
                    "clientName":r.get::<_,String>(2)?,"scope":r.get::<_,String>(3)?,
                    "lastActiveAt":display_date(r.get(4)?)}),
            ))
        })?
    {
        let (family, row) = row?;
        if seen.insert(family) {
            rows.push(row);
        }
    }
    Ok(Value::Array(rows))
}

pub fn revoke(app: &App, c: &Call, user: i64) -> Result {
    let id = c
        .path
        .strip_prefix(PATH)
        .and_then(|s| s.strip_prefix('/'))
        .ok_or_else(invalid)?;
    if app.db()?.execute(
        "UPDATE personal_access_tokens SET revoked=true WHERE user_id=? AND id=? AND revoked=false",
        params![user, id],
    )? == 0
    {
        return Err(err(404, "not_found"));
    }
    Ok(json!({"status":"revoked"}))
}
