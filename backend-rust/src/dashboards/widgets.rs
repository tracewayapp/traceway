use super::*;
/// A source holding a PromQL, LogQL or TraceQL query instead of a metric name.
pub(super) fn is_query(source: &Value) -> bool {
    matches!(
        source["type"].as_str(),
        Some("promql" | "logql" | "traceql")
    )
}
fn allowed(widget_type: &str) -> Result<()> {
    if !matches!(
        widget_type,
        "line_chart"
            | "area_chart"
            | "stacked_area"
            | "bar_chart"
            | "single_value"
            | "gauge"
            | "table"
            | "rating_bar"
            | "breakdown_table"
    ) {
        return Err(validation(
            "Widget type must be one of: line_chart, area_chart, stacked_area, bar_chart, single_value, gauge, table, rating_bar, breakdown_table.",
        ));
    }
    Ok(())
}
fn sized(config: &Value) -> Result<()> {
    if config.to_string().len() > 32768 {
        return Err(validation("Widget configuration is too large."));
    }
    Ok(())
}
/// Go's validateWidgetConfig: the config must decode into its sources before any is judged.
fn check_config(widget_type: &str, config: &Value) -> Result<()> {
    let bad = || validation("Invalid widget configuration.");
    let sources = match config {
        Value::Null => &[][..],
        Value::Object(m) => match m.get("sources") {
            None | Some(Value::Null) => &[][..],
            Some(Value::Array(a)) => a.as_slice(),
            _ => return Err(bad()),
        },
        _ => return Err(bad()),
    };
    for s in sources {
        let typed = ["type", "name", "query"]
            .iter()
            .all(|k| matches!(s.get(*k), None | Some(Value::Null | Value::String(_))))
            && matches!(s.get("instant"), None | Some(Value::Null | Value::Bool(_)));
        if !(s.is_null() || s.is_object() && typed) {
            return Err(bad());
        }
    }
    let mut valid = false;
    for s in sources {
        if is_query(s) {
            if matches!(widget_type, "rating_bar" | "breakdown_table") {
                return Err(validation(
                    "Rating Bar and Breakdown Table widgets take metric sources only.",
                ));
            }
            let text = s["query"].as_str().unwrap_or_default();
            match s["type"].as_str() {
                Some("logql") => query::validate_logql_widget(text)?,
                Some("traceql") => query::validate_traceql_widget(text)?,
                _ => query::validate_widget(text)?,
            }
            valid = true;
        } else if s["name"].as_str().is_some_and(|s| !s.trim().is_empty()) {
            valid = true
        }
    }
    if !valid {
        return Err(validation("Please select a Metric."));
    }
    Ok(())
}
impl Widget {
    pub(super) fn validate(&self) -> Result<()> {
        if self.title.is_empty() {
            return Err(validation("Every widget needs a title."));
        }
        allowed(&self.widget_type)?;
        sized(&self.config)?;
        check_config(&self.widget_type, &self.config)
    }
}
pub(super) enum Request {
    Change {
        title: String,
        widget_type: String,
        config: Option<Value>,
    },
    Order(Vec<String>),
}
/// The body of a widget write, checked before the dashboard is looked up as Go does.
pub(super) fn request(c: &Call, tail: &[&str]) -> Result<Option<Request>> {
    let add = match (c.method.as_str(), tail) {
        ("PUT", ["widgets", "reorder"]) => {
            #[derive(Deserialize)]
            struct Order {
                #[serde(rename = "widgetIds")]
                ids: Option<Vec<String>>,
            }
            let ids = parse::<Order>(&c.body)?.ids.unwrap_or_default();
            if ids.is_empty() {
                return Err(invalid());
            }
            return Ok(Some(Request::Order(ids)));
        }
        ("POST", ["widgets"]) => true,
        ("PUT", ["widgets", _]) => false,
        _ => return Ok(None),
    };
    let raw: Value = parse(&c.body)?;
    if !(raw.is_object() || raw.is_null()) {
        return Err(invalid());
    }
    let text = |k: &str| match raw.get(k) {
        None | Some(Value::Null) => Ok(String::new()),
        Some(Value::String(s)) => Ok(s.clone()),
        Some(_) => Err(invalid()),
    };
    let (title, widget_type) = (text("title")?, text("widgetType")?);
    if widget_type.is_empty() {
        return Err(invalid());
    }
    let mut config = raw.get("config").cloned();
    if add && config.is_none() {
        config = Some(json!({}));
    }
    if let Some(config) = &config {
        sized(config)?;
        check_config(widget_type.trim(), config)?;
    }
    let title = title.trim().to_string();
    if title.is_empty() {
        return Err(validation("Title is required."));
    }
    let widget_type = widget_type.trim().to_string();
    allowed(&widget_type)?;
    Ok(Some(Request::Change {
        title,
        widget_type,
        config,
    }))
}
fn toggle(db: &Connection, b: &Board, p: &Project, id: &str) -> Result {
    if p.readonly {
        return Err(denied());
    }
    if !b.applied(db)?.contains(&p.id) {
        return Err(err(404, "Dashboard is not applied to this project"));
    }
    let w = b
        .def
        .widgets
        .iter()
        .find(|w| w.id == id)
        .ok_or(err(404, "Widget not found"))?;
    let on=db.execute("DELETE FROM starred_dashboard_widgets WHERE project_id=? AND dashboard_id=? AND widget_id=?",params![p.id,b.id,w.id])?==0;
    if on {
        let col = w.config["colSpan"]
            .as_i64()
            .filter(|n| (1..=3).contains(n))
            .unwrap_or(1);
        let size = w.config["size"]
            .as_str()
            .filter(|n| matches!(*n, "sm" | "md" | "lg"))
            .unwrap_or("sm");
        db.execute("INSERT INTO starred_dashboard_widgets(project_id,dashboard_id,widget_id,position,col_span,size,created_at) VALUES(?,?,?,(SELECT COALESCE(MAX(position),-1)+1 FROM starred_dashboard_widgets WHERE project_id=?),?,?,?)",params![p.id,b.id,w.id,p.id,col,size,now()])?;
    }
    Ok(json!({"id":w.id,"isStarred":on}))
}
pub(super) fn edit(
    db: &Connection,
    c: &Call,
    p: Option<&Project>,
    user: i64,
    mut b: Board,
    tail: &[&str],
    request: Option<Request>,
) -> Result {
    let find = |id: &str| {
        b.def
            .widgets
            .iter()
            .position(|w| w.id == id)
            .ok_or(err(404, "Widget not found"))
    };
    let result = match (c.method.as_str(), tail) {
        ("PUT", [id, "star"]) => {
            return toggle(db, &b, p.ok_or_else(invalid)?, id);
        }
        ("PUT", ["reorder"]) => {
            let Some(Request::Order(ids)) = request else {
                return Err(invalid());
            };
            let stale =
                || validation("The widget list is out of date. Please refresh and try again.");
            if ids.len() != b.def.widgets.len()
                || ids.iter().collect::<HashSet<_>>().len() != ids.len()
            {
                return Err(stale());
            }
            b.def.widgets = ids
                .iter()
                .map(|id| {
                    find(id)
                        .map(|i| b.def.widgets[i].clone())
                        .map_err(|_| stale())
                })
                .collect::<Result<_>>()?;
            json!({"reordered":true})
        }
        ("POST", []) | ("PUT", [_]) => {
            let Some(Request::Change {
                title,
                widget_type,
                config,
            }) = request
            else {
                return Err(invalid());
            };
            let i = if let Some(id) = tail.first() {
                let i = find(id)?;
                let w = &mut b.def.widgets[i];
                if config.is_none() && widget_type != w.widget_type {
                    check_config(&widget_type, &w.config)?;
                }
                w.title = title;
                w.widget_type = widget_type;
                if let Some(config) = config {
                    w.config = config
                }
                i
            } else {
                b.def.widgets.push(Widget {
                    id: String::new(),
                    title,
                    widget_type,
                    config: config.unwrap_or_default(),
                });
                b.def.widgets.len() - 1
            };
            b.def.clean(false)?;
            json!(b.def.widgets[i])
        }
        ("DELETE", [id]) => {
            let Ok(i) = find(id) else {
                return Ok(json!({"deleted":true}));
            };
            b.def.widgets.remove(i);
            json!({"deleted":true})
        }
        _ => return Err(missing()),
    };
    b.save(db, user)?;
    Ok(result)
}
pub(super) fn home(db: &Connection, c: &Call, p: &Project, id: &str) -> Result {
    if c.method == "PUT" && p.readonly {
        return Err(denied());
    }
    if c.method == "PUT" && id == "reorder" {
        let input: Value = parse(&c.body)?;
        let (key, table, column) = if c.path.starts_with("dashboards/") {
            ("dashboardIds", "project_dashboards", "dashboard_id")
        } else {
            ("ids", "starred_dashboard_widgets", "id")
        };
        let ids: Vec<i64> = serde_json::from_value(input[key].clone()).map_err(|_| invalid())?;
        if ids.is_empty() {
            return Err(invalid());
        }
        let (select, label) = if key == "ids" {
            (
                "SELECT s.id FROM starred_dashboard_widgets s JOIN project_dashboards pd ON pd.dashboard_id=s.dashboard_id AND pd.project_id=s.project_id WHERE s.project_id=?",
                "widget",
            )
        } else {
            (
                "SELECT dashboard_id FROM project_dashboards WHERE project_id=?",
                "dashboard",
            )
        };
        let mut existing = db
            .prepare(select)?
            .query_map([&p.id], |r| r.get(0))?
            .collect::<rusqlite::Result<HashSet<i64>>>()?;
        if ids.len() != existing.len() || !ids.iter().all(|i| existing.remove(i)) {
            return Err(validation(&format!(
                "The {label} list is out of date. Please refresh and try again."
            )));
        }
        for (pos, i) in ids.iter().enumerate() {
            db.execute(
                &format!("UPDATE {table} SET position=? WHERE project_id=? AND {column}=?"),
                params![pos, p.id, i],
            )?;
        }
        return Ok(json!({"reordered":true}));
    }
    if c.method == "PUT" {
        #[derive(Deserialize)]
        #[serde(default, rename_all = "camelCase")]
        #[derive(Default)]
        struct Layout {
            #[serde(deserialize_with = "nullable")]
            col_span: i64,
            #[serde(deserialize_with = "nullable")]
            size: String,
        }
        let key = id
            .parse::<i64>()
            .map_err(|_| err(400, "Invalid starred widget id"))?;
        let v: Layout = parse(&c.body)?;
        if !(1..=3).contains(&v.col_span) {
            return Err(validation("Width must be between 1 and 3 columns."));
        }
        let col = v.col_span;
        let size = v.size.as_str();
        if !matches!(size, "sm" | "md" | "lg") {
            return Err(validation("Height must be one of: sm, md, lg."));
        }
        if db.execute(
            "UPDATE starred_dashboard_widgets SET size=?,col_span=? WHERE id=? AND project_id=?",
            params![size, col, key, p.id],
        )? == 0
        {
            return Err(err(404, "Starred widget not found"));
        }
        return Ok(db.query_row("SELECT dashboard_id,widget_id,position,created_at FROM starred_dashboard_widgets WHERE id=?",[key],|r|Ok(json!({"id":key,"projectId":p.id,"dashboardId":r.get::<_,i64>(0)?,"widgetId":r.get::<_,String>(1)?,"position":r.get::<_,i64>(2)?,"colSpan":col,"size":size,"createdAt":display_date(r.get(3)?)})))?);
    }
    let boards = project_boards(db, &p.id)?;
    let mut list = vec![];
    let mut stmt=db.prepare("SELECT id,dashboard_id,widget_id,position,col_span,size FROM starred_dashboard_widgets WHERE project_id=? ORDER BY position,id")?;
    let mut rows = stmt.query([&p.id])?;
    while let Some(r) = rows.next()? {
        let id: i64 = r.get(1)?;
        let wid: String = r.get(2)?;
        if let Some(w) = boards
            .iter()
            .find(|b| b.id == id)
            .and_then(|b| b.def.widgets.iter().find(|w| w.id == wid))
        {
            list.push(json!({"id":r.get::<_,i64>(0)?,"dashboardId":id,"widgetId":wid,"title":w.title,"widgetType":w.widget_type,"config":w.config,"homePosition":r.get::<_,i64>(3)?,"homeColSpan":r.get::<_,i64>(4)?,"homeSize":r.get::<_,String>(5)?}))
        }
    }
    Ok(Value::Array(list))
}
