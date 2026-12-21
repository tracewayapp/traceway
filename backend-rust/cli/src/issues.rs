use super::*;

pub(super) fn filter(row: &mut Value) {
    select(
        row,
        &[
            "id",
            "exceptionHash",
            "stackTrace",
            "recordedAt",
            "traceId",
            "spanId",
            "traceType",
            "serverName",
            "appVersion",
            "isMessage",
            "attributes",
            "sessionId",
        ],
    );
    if let Some(obj) = row.as_object_mut() {
        obj.retain(|k, v| {
            matches!(
                k.as_str(),
                "stackTrace" | "exceptionHash" | "id" | "recordedAt"
            ) || !(v.is_null()
                || v == ""
                || v == false
                || v.as_object().is_some_and(|o| o.is_empty()))
        });
    }
}

pub(super) fn group(out: &mut Value) {
    select(
        out,
        &["group", "occurrences", "pagination", "relatedEntity"],
    );
    if let Some(rows) = out["occurrences"].as_array_mut() {
        rows.iter_mut().for_each(filter);
    }
}

pub fn run<const WRITE: bool>(
    args: &Args,
    session: &mut Session,
    project: &[(&str, &str)],
    action: &ExceptionCmd,
) -> Result {
    let base = "exception-stack-traces";
    match action {
        ExceptionCmd::Archive { hashes } | ExceptionCmd::Unarchive { hashes } => {
            if !WRITE {
                return Err(usage("Unknown command"));
            }
            let verb = if matches!(action, ExceptionCmd::Archive { .. }) {
                "archive"
            } else {
                "unarchive"
            };
            let mut summary = vec![format!(
                "About to {verb} {} exception group(s):",
                hashes.len()
            )];
            summary.extend(hashes.iter().map(|h| format!("  - {h}")));
            confirm(args, &summary)?;
            session.request(
                &format!("{base}/{verb}"),
                project,
                Some(json!({"hashes":hashes})),
            )?;
            Ok(json!({"action":verb,"count":hashes.len(),"hashes":hashes}))
        }
        ExceptionCmd::List {
            range,
            pagination,
            order_by,
            search,
            search_type,
            include_archived,
        } => {
            let (from, to) = range.resolve()?;
            if !matches!(search_type.as_str(), "text" | "regex") {
                return Err(usage("invalid search type"));
            }
            let column = match order_by.as_str() {
                "lastSeen" => "last_seen",
                "firstSeen" => "first_seen",
                "count" => "count",
                _ => return Err(usage("invalid order by")),
            };
            session.request(base,project,Some(json!({
                "fromDate":from,"toDate":to,"pagination":pagination.body()?,
                "orderBy":column,"search":search,"searchType":search_type,"includeArchived":include_archived
            })))
        }
        ExceptionCmd::Show { hash, pagination } => {
            if hash.is_empty() || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(usage("invalid exception hash"));
            }
            let body = json!({"pagination":pagination.body()?});
            let mut result =
                match session.request(&format!("{base}/{hash}"), project, Some(body.clone())) {
                    Err(original) if original.code == 5 && (4..16).contains(&hash.len()) => {
                        let hash = resolve_prefix::<WRITE>(session, project, hash, original)?;
                        session.request(&format!("{base}/{hash}"), project, Some(body))?
                    }
                    r => r?,
                };
            group(&mut result);
            Ok(result)
        }
        ExceptionCmd::Occurrence { id, recorded_at } => {
            let at = recorded_at
                .as_ref()
                .ok_or_else(|| usage("timestamp required: --recorded-at is required"))?;
            chrono::DateTime::parse_from_rfc3339(at).map_err(|_| usage("invalid --recorded-at"))?;
            if id.is_empty() || !id.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
                return Err(usage("invalid exception id"));
            }
            let mut result = session.request(
                &format!("{base}/by-id/{id}"),
                project,
                Some(json!({"recordedAt":at})),
            )?;
            filter(&mut result["exception"]);
            Ok(result)
        }
    }
}

fn resolve_prefix<const WRITE: bool>(
    session: &mut Session,
    project: &[(&str, &str)],
    prefix: &str,
    mut original: Failure,
) -> Result<String> {
    let now = Utc::now();
    let mut found = vec![];
    let lower = prefix.to_ascii_lowercase();
    for page in 1..=10 {
        let response = session.request(
            "exception-stack-traces",
            project,
            Some(json!({
                "fromDate":now-chrono::Duration::days(30),"toDate":now,"orderBy":"last_seen",
                "pagination":{"page":page,"pageSize":100},"includeArchived":true
            })),
        )?;
        let rows = response["data"]
            .as_array()
            .map(Vec::as_slice)
            .unwrap_or_default();
        found.extend(
            rows.iter()
                .filter_map(|row| row["exceptionHash"].as_str())
                .filter(|s| s.to_ascii_lowercase().starts_with(&lower))
                .map(String::from),
        );
        if rows.len() < 100
            || page
                >= response["pagination"]["totalPages"]
                    .as_u64()
                    .unwrap_or_default()
        {
            break;
        }
    }
    let binary = if WRITE { "traceway-write" } else { "traceway" };
    match found.len() {
        0 => {
            original.hint = format!(
                "no exception group of the last 30 days starts with {prefix}; {binary} exceptions list --since 30d prints the full hashes"
            );
            Err(original)
        }
        1 => Ok(found.remove(0)),
        n => {
            let mut e = usage(format!(
                "exception hash prefix {prefix:?} matches {n} groups: {}",
                found.join(", ")
            ));
            e.hint = format!(
                "pass more characters of the hash, or the full hash from {binary} exceptions list"
            );
            Err(e)
        }
    }
}
