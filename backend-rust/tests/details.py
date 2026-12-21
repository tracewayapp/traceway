import time
import unittest
from native import frame, ROOT, HEX, CHILD, LEAF, SESSION
from server import AT, CLICKHOUSE, EMPTY, PAGE, SQLITE_TELEMETRY, WINDOW, clickhouse, fresh, iso, logs, TRACE
from traces import batch


class Details(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()
        self.c.call("POST", "report", frame(), token=self.c.ingest)

    def post(self,path,**options):
        return self.c.call("POST",path,dict(WINDOW,**PAGE,**options),scoped=True)

    def test_runs(self):
        self.assertEqual(self.post("endpoints")["pagination"]["total"],2)
        route = "endpoints/endpoint?endpoint=GET%20%2Forders"
        result = self.post(route,search="North")
        self.assertEqual(result["data"][0]["id"],ROOT)
        self.assertEqual(result["stats"]["errorRate"],100)
        self.assertEqual(result["stats"]["medianDuration"],50)
        south = self.post(route,search="South")
        self.assertEqual(south["data"],EMPTY)
        self.assertEqual(south["stats"]["count"],1)
        points = self.post("endpoints/chart",metricType="p95",intervalMinutes=1)["series"]
        self.assertEqual(next(p["value"] for p in points if p["endpoint"]=="GET /orders"),50)
        endpoint = self.post("endpoints/"+ROOT,recordedAt=iso(AT))
        self.assertEqual(endpoint["endpoint"]["attributes"],{"customer":"north"})
        self.assertEqual(endpoint["exception"]["stackTrace"],"Error: failed")
        self.assertTrue(endpoint["hasSpans"])
        self.assertEqual({s["spanId"] for s in endpoint["spans"]},{s.replace("-","") for s in [CHILD,LEAF]})
        task, = self.post("tasks")["data"]
        self.assertEqual(self.post("tasks/task?task=cleanup")["stats"]["avgDuration"],10)
        run = self.post("tasks/"+task["id"],recordedAt=task["recordedAt"])
        self.assertEqual(run["task"]["taskName"],"cleanup")
        self.assertFalse(run["hasSpans"])
        node, = self.post("distributed-traces/"+HEX,recordedAt=iso(AT))["nodes"]
        self.assertEqual(node["endpoint"]["id"],ROOT)
        self.assertEqual(node["exception"]["exceptionHash"],endpoint["exception"]["exceptionHash"])
        self.assertEqual(len(node["spans"]),2)
        self.c.call("POST","otel/v1/traces",batch(),token=self.c.ingest)
        nodes = self.post("distributed-traces/"+TRACE,recordedAt=iso(AT))["nodes"]
        self.assertEqual({n["traceType"] for n in nodes},{"endpoint","task"})
        self.assertIn("SELECT",[s["name"] for n in nodes for s in n["spans"]])

    def test_lists_and_series(self):
        # FindAll pages every run in the range: no search, filter or direction applies.
        for path in ["endpoints", "tasks"]:
            every = [r["id"] for r in self.post(path)["data"]]
            self.assertTrue(every)
            for options in [dict(search="nothing-matches"), dict(rootFilter="root", methodFilter="POST")]:
                self.assertEqual([r["id"] for r in self.post(path, **options)["data"]], every)
        rows = self.post("endpoints", orderBy="status_code", sortDirection="asc")["data"]
        self.assertEqual([r["statusCode"] for r in rows], sorted((r["statusCode"] for r in rows), reverse=True))
        since = f"from={iso(AT-60)}&to={iso(AT+180)}"
        self.assertEqual(self.c.call("GET", f"metrics/discover?{since}", scoped=True)["metrics"],
                         [dict(name="orders", tagKeys=["server_name"], metricType="gauge")])
        self.c.call("POST", "otel/v1/logs", logs(1), token=self.c.ingest)
        row, = self.post("logs")["data"]
        self.assertEqual(row["scopeAttributes"], {} if CLICKHOUSE else None)
        bucket, = self.c.call("POST", "spans/series", dict(WINDOW, intervalMinutes=1440), scoped=True)["buckets"]
        # ClickHouse and DuckDB weigh both neighbours of a quantile, Go's SQLite path steps from the lower.
        self.assertEqual((bucket["p50"], bucket["p95"]), (10, 43.99999999999999 if SQLITE_TELEMETRY else 44))

    def test_ownership(self):
        data = batch()
        items = data["resourceSpans"][0]["scopeSpans"][0]["spans"]
        root, sql, child, job, _ = items
        job["parentSpanId"] = root["spanId"]
        sql["parentSpanId"] = job["spanId"]
        orphan = dict(sql,spanId=f"{5:016x}",parentSpanId=f"{6:016x}")
        items.append(orphan)
        for span,name in [(sql,"Database"),(orphan,"Orphan")]:
            span["events"] = [dict(name="exception", timeUnixNano=span["startTimeUnixNano"],
                attributes=[dict(key="exception.stacktrace",value=dict(stringValue=name+"Error: failed"))])]
        self.c.call("POST","otel/v1/traces",data,token=self.c.ingest)
        result = self.post("distributed-traces/"+TRACE,recordedAt=iso(AT))["nodes"]
        self.assertEqual(len(result),3,result)
        nodes = {n["traceType"]:n for n in result}
        self.assertNotIn("exception",nodes["endpoint"])
        self.assertIn(orphan["spanId"],[s["spanId"] for s in nodes["endpoint"]["spans"]])
        self.assertEqual(nodes["task"]["parentEntitySpanId"],root["spanId"])
        self.assertIn("DatabaseError",nodes["task"]["exception"]["stackTrace"])
        self.assertEqual(nodes["exception"]["spanId"],orphan["spanId"])
        self.assertIn("OrphanError",nodes["exception"]["exception"]["stackTrace"])
        self.assertEqual(nodes["exception"]["spans"],[])
        self.assertNotIn("messages",nodes["task"])

    def test_owner_of_a_retried_span(self):
        """An exporter's retry can store a span twice: the longer copy names the parent everywhere."""
        data = batch()
        items = data["resourceSpans"][0]["scopeSpans"][0]["spans"]
        root, sql, child, *_ = items
        child["attributes"] = [dict(key=k,value=dict(stringValue=v)) for k,v in [("http.request.method","GET"),("http.route","/other")]]
        sql["events"] = [dict(name="exception",timeUnixNano=sql["startTimeUnixNano"],
            attributes=[dict(key="exception.stacktrace",value=dict(stringValue="DatabaseError: failed"))])]
        later = int(sql["startTimeUnixNano"])+5*10**6
        items[:] = [root,child,sql,dict(sql,parentSpanId=child["spanId"],events=[],startTimeUnixNano=str(later),endTimeUnixNano=str(later+10**6))]
        self.c.call("POST","otel/v1/traces",data,token=self.c.ingest)
        issue = next(i for i in self.post("exception-stack-traces")["data"] if "DatabaseError" in i["stackTrace"])
        related = self.post("exception-stack-traces/"+issue["exceptionHash"])["relatedEntity"]
        self.assertEqual((related["name"],related["traceType"]),("GET /items","endpoint"))

    @unittest.skipUnless(CLICKHOUSE, "the embedded stores read any trace")
    def test_trace_past_the_read_limit(self):
        self.c.call("POST","otel/v1/traces",batch(),token=self.c.ingest)
        clickhouse(f"""INSERT INTO spans_v2 (project_id,trace_id,span_id,parent_span_id,name,duration,recorded_at,start_time_unix_nano)
            SELECT toUUID('{self.c.project}'),'{TRACE}',leftPad(lower(hex(number+100)),16,'0'),'{1:016x}','many',1,
            toDateTime64({AT},9),{AT}*1000000000 FROM numbers(1100000)""")
        status = dict(state="unavailable",reasons=["read_limit"])
        nodes = self.post("distributed-traces/"+TRACE,recordedAt=iso(AT))["nodes"]
        self.assertEqual([(n["spanGraphStatus"],n["spans"]) for n in nodes],[(status,[])]*len(nodes))
        run, = [r for r in self.post("endpoints")["data"] if r["endpoint"]=="GET /items" and r["duration"]==80*10**6]
        detail = self.post("endpoints/"+run["id"],recordedAt=iso(AT))
        self.assertEqual((detail["spanGraphStatus"],detail["hasSpans"]),(status,False))
        whole = self.c.call("GET",f"spans/traces/{TRACE}?at={iso(AT)}",scoped=True)
        self.assertEqual((whole["spanGraphStatus"],whole["spans"]),(status,[]))

    def test_attribute_limit(self):
        data = batch()
        sql = data["resourceSpans"][0]["scopeSpans"][0]["spans"][1]
        sql["attributes"].append(dict(key="large",value=dict(stringValue="x"*(257*1024))))
        self.c.call("POST","otel/v1/traces",data,token=self.c.ingest)
        url = f'spans/traces/{TRACE}/spans/{sql["spanId"]}/attributes?at={iso(AT)}'
        self.assertEqual(self.c.call("GET",url,scoped=True),dict(attributes={},attributesOmitted=True))
        nodes = self.post("distributed-traces/"+TRACE,recordedAt=iso(AT))["nodes"]
        node = next(n for n in nodes if n["traceType"]=="endpoint")
        self.assertEqual(node["spanGraphStatus"],dict(state="partial",reasons=["attribute_size"],omittedAttributes=1))
        child = next(s for s in node["spans"] if s["spanId"]==sql["spanId"])
        self.assertTrue(child["attributesOmitted"])
        self.assertNotIn("attributes",child)

    def test_browser(self):
        sid = "847d372e-6117-4ea6-92dc-e93b236e8311"
        def event(i,name,**extra):
            fields = {"session.id":sid.upper(),**extra}
            return dict(eventName=name,timeUnixNano=str((AT+i)*10**9),
                        attributes=[dict(key=k,value=dict(stringValue=v)) for k,v in fields.items()],
                        severityNumber=13,body=dict(stringValue="hi"))
        start = {"traceway.session.started_at":str(AT*1000)}
        records = [event(0,"session.start"),event(1,"browser.console"),
                   event(2,"browser.navigation",**{"url.full":"/pay"}),
                   event(3,"browser.user_action.click",**{"app.widget.id":"pay"}),
                   event(4,"session.end",**start,customer="West"),
                   event(5,"session.end",customer="ignored")]
        data = dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=records)])])
        self.c.call("POST","otel/v1/logs",data,token=self.c.ingest)
        row, = self.post("sessions",search="west")["data"]
        self.assertEqual(row["duration"],4000000000)
        self.assertEqual(row["id"],sid)
        self.assertNotIn("session.id",row["attributes"])
        timeline = self.c.call("GET",f"sessions/{sid}/timeline?from={iso(AT-1)}&to={iso(AT+20)}",scoped=True)
        self.assertEqual(timeline["logs"],[dict(type="log",level="warn",message="hi",timestamp=iso(AT+1))])
        nav,tap = timeline["actions"]
        self.assertEqual((nav["to"],tap["data"]["id"]),("/pay","pay"))

    def test_timeline_order(self):
        """Timeline objects are written as Go writes them: struct fields in order, maps sorted, and a custom
        event keeps its first 20 attributes by name."""
        sid = "947d372e-6117-4ea6-92dc-e93b236e8311"
        def event(i, name, **extra):
            fields = {"session.id": sid, **extra}
            return dict(eventName=name, timeUnixNano=str((AT+i)*10**9), severityNumber=9, body=dict(stringValue="x"),
                        attributes=[dict(key=k, value=dict(stringValue=v)) for k, v in fields.items()])
        wide = {f"k{n:02d}": str(n) for n in range(25, 0, -1)}
        records = [event(0, "session.start"), event(1, "browser.console"),
                   event(2, "browser.user_action.click", **{"app.widget.text": "Pay", "app.widget.id": "pay"}),
                   event(3, "traceway.action", **{"traceway.action.name": "a", "traceway.action.category": "c",
                                                  "traceway.action.data": '{"z":1,"a":{"y":1,"b":2}}'}),
                   event(4, "checkout.done", **wide)]
        self.c.call("POST", "otel/v1/logs", dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=records)])]),
                    token=self.c.ingest)
        timeline = self.c.call("GET", f"sessions/{sid}/timeline?from={iso(AT-1)}&to={iso(AT+20)}", scoped=True)
        self.assertEqual(list(timeline), ["logs", "actions", "truncated"])
        click, action, custom = timeline["actions"]
        self.assertEqual(list(click["data"]), ["id", "text"])
        self.assertEqual((list(action["data"]), list(action["data"]["a"])), (["a", "z"], ["b", "y"]))
        self.assertEqual(list(custom["data"]), [f"k{n:02d}" for n in range(1, 21)])
        self.assertEqual(list(custom), ["type", "timestamp", "category", "name", "data"])

    def test_sessions(self):
        s = "sessions/"+SESSION
        def get(suffix):
            return self.c.call("GET",s+suffix,scoped=True)
        session, = self.post("sessions",search="127.0.0.1")["data"]
        self.assertEqual(session["duration"],15*10**9)
        self.assertEqual(self.post("sessions",search="missing")["data"],EMPTY)
        view = self.post(s,startedAt=iso(AT))
        self.assertEqual(view["session"],session)
        self.assertEqual(view["exceptions"][0]["stackTrace"],"Error: failed")
        self.assertEqual(self.c.call("GET","sessions/recording-reasons",scoped=True)["reasons"],[])
        path = "/recording?startedAt="+iso(AT)
        self.assertEqual(get(path)["events"],[])
        query = "/timeline?from="+iso(AT)+"&to="+iso(AT+120)
        self.assertEqual(get(query),dict(logs=[],actions=[],truncated=False))
        self.c.call("GET",s+"/timeline?from="+iso(AT)+"&to="+iso(AT+10801),status=422,scoped=True)
        segments = [dict(sessionId=SESSION,segmentIndex=i,endedAt=iso(AT+i),
                         events=[dict(type=3,timestamp=(AT+i)*1000)]) for i in [3,1]]
        self.c.call("POST","recordings",dict(segments=segments),token=self.c.ingest)
        for _ in range(60):
            events = get(path)["events"]
            if len(events)==2:
                break
            time.sleep(.1)
        self.assertEqual([x["timestamp"] for x in events],[(AT+1)*1000,(AT+3)*1000])


if __name__ == "__main__":
    unittest.main()
