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
            confirm(
                args,
                format!("Confirm {verb} of exception groups {hashes:?}?"),
            )?;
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
            let mut result = session.request(
                &format!("{base}/{hash}"),
                project,
                Some(json!({"pagination":pagination.body()?})),
            )?;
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
