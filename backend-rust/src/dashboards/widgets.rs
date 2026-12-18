use super::*;
/// A source holding a PromQL or LogQL query instead of a metric name.
pub(super) fn is_query(source: &Value) -> bool {
    matches!(source["type"].as_str(), Some("promql" | "logql"))
}
impl Widget {
    pub(super) fn validate(&self) -> Result<()> {
        if self.title.is_empty() {
            return Err(validation("Every widget needs a title."));
        }
        if !matches!(
            self.widget_type.as_str(),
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
        if self.config.to_string().len() > 32768 {
            return Err(validation("Widget configuration is too large."));
        }
        let mut valid = false;
        for s in self.config["sources"].as_array().into_iter().flatten() {
            if is_query(s) {
                if matches!(self.widget_type.as_str(), "rating_bar" | "breakdown_table") {
                    return Err(validation(
                        "Rating Bar and Breakdown Table widgets take metric sources only.",
                    ));
                }
                let text = s["query"].as_str().unwrap_or_default();
                if s["type"] == "logql" {
                    query::validate_logql_widget(text)?;
                } else {
                    query::validate_widget(text)?;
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
}
fn toggle(db: &Connection, b: &Board, p: &Project, w: &Widget) -> Result {
    if p.readonly {
        return Err(denied());
    }
    if !b.applied(db)?.contains(&p.id) {
        return Err(missing());
    }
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
            return toggle(db, &b, p.ok_or_else(invalid)?, &b.def.widgets[find(id)?]);
        }
        ("PUT", ["reorder"]) => {
            #[derive(Deserialize)]
            struct Order {
                #[serde(rename = "widgetIds")]
                ids: Vec<String>,
            }
            let ids = parse::<Order>(&c.body)?.ids;
            if ids.is_empty() {
                return Err(invalid());
            }
            if ids.len() != b.def.widgets.len()
                || ids.iter().collect::<HashSet<_>>().len() != ids.len()
            {
                return Err(validation("Include every widget exactly once."));
            }
            b.def.widgets = ids
                .iter()
                .map(|id| {
                    find(id)
                        .map(|i| b.def.widgets[i].clone())
                        .map_err(|_| validation("Unknown widget."))
                })
                .collect::<Result<_>>()?;
            json!({"reordered":true})
        }
        ("POST", []) | ("PUT", [_]) => {
            let raw: Value = parse(&c.body)?;
            let mut widget: Widget = serde_json::from_value(raw.clone()).map_err(|_| invalid())?;
            if widget.widget_type.is_empty() {
                return Err(invalid());
            }
            let i = if let Some(id) = tail.first() {
                let i = find(id)?;
                widget.id = id.to_string();
                if raw.get("config").is_none() {
                    widget.config = b.def.widgets[i].config.clone()
                }
                b.def.widgets[i] = widget;
                i
            } else {
                widget.id.clear();
                b.def.widgets.push(widget);
                b.def.widgets.len() - 1
            };
            b.def.clean(true)?;
            json!(b.def.widgets[i])
        }
        ("DELETE", [id]) => {
            let i = find(id)?;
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
        let key = id.parse::<i64>().map_err(|_| invalid())?;
        let v: Value = parse(&c.body)?;
        let size = v["size"]
            .as_str()
            .filter(|s| matches!(*s, "sm" | "md" | "lg"))
            .ok_or_else(|| validation("Invalid size."))?;
        let col = v["colSpan"]
            .as_i64()
            .filter(|n| (1..=3).contains(n))
            .ok_or_else(|| validation("Invalid column span."))?;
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
