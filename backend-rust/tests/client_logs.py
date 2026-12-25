"""Client log quotas share neither backend allowances nor lifecycle capacity."""
import hashlib
import unittest
from server import fresh, logs, iso, AT, PAGE, WINDOW


class Quotas(unittest.TestCase):
    def test_log_budget(self):
        c=self.enterContext(fresh(CLIENT_LOG_LIMIT_30S="2"))
        c.register(framework="react")
        batch=logs(7)
        rows=batch["resourceLogs"][0]["scopeLogs"][0]["logRecords"]
        for key in ("device.id","private"):
            rows[2]["attributes"].append(dict(key=key,value=dict(stringValue="client-1")))
        for i in [3,4]:
            rows[i]["eventName"]="exception"
        rows[5]["eventName"]="session.start"
        rows[6]["attributes"].append(dict(key="event.name",value=dict(stringValue="session.end")))
        def send(b,token):
            return c.call("POST","otel/v1/logs",b,token=token)
        def rejected(n):
            return dict(partialSuccess=dict(rejectedLogRecords=str(n),errorMessage="Client log rate limit exceeded; excess records discarded"))
        self.assertEqual(send(batch,c.ingest),rejected(3))
        self.assertEqual(send(logs(1),c.ingest),rejected(1))
        self.assertEqual({v["body"] for v in c.query()["data"]},{"Order 0","Order 1","Order 5","Order 6"})
        message="Client log volume exceeded: review this device or shared network"
        digest=hashlib.sha256(message.encode()).hexdigest()[:16]
        def issues(suffix=""):
            return c.call("POST","exception-stack-traces"+suffix,{**PAGE,**WINDOW,"toDate":iso(AT+1200)},scoped=True)
        review,=issues()["data"]
        self.assertEqual((review["count"],review["exceptionHash"],review["stackTrace"]),(1,digest,message))
        detail=issues("/"+digest)
        self.assertIn("client_log_rate_limit",str(detail))
        self.assertIn("client-1",str(detail))
        self.assertNotIn("private",str(detail))
        for framework in ("flutter","opentelemetry"):
            other=c.call("POST","projects",dict(name=framework,framework=framework),scoped=True,status=201)["token"]
            self.assertEqual(send(logs(3),other),{} if framework=="opentelemetry" else rejected(1))

    def test_native_messages(self):
        c=self.enterContext(fresh(CLIENT_LOG_LIMIT_30S="2"))
        c.register(framework="react")
        session="11111111-2222-4333-8444-555555555555"
        def send(token,*messages):
            rows=[dict(stackTrace=m,isMessage=True,recordedAt=iso(AT),sessionId=session,
                       attributes={"device.id":"client-1","private":"x"}) for m in messages]
            rows.append(dict(stackTrace="E: kept",recordedAt=iso(AT)))
            c.call("POST","report",dict(collectionFrames=[dict(stackTraces=rows)]),token=token)
            return c.last_headers.get("X-Traceway-Dropped-Logs")
        self.assertIsNone(send(c.ingest,"one"))
        self.assertEqual(send(c.ingest,"two","three","four"),"2")
        self.assertEqual(send(c.ingest,"five"),"1")
        def found():
            data=c.call("POST","exception-stack-traces",{**PAGE,**WINDOW,"toDate":iso(AT+1200)},scoped=True)["data"]
            return {v["stackTrace"]:(v["count"],v["exceptionHash"]) for v in data}
        stored=found()
        review="Client log volume exceeded: review this device or shared network"
        self.assertEqual({k:v[0] for k,v in stored.items()},{"one":1,"two":1,"E: kept":3,review:1})
        detail=str(c.call("POST","exception-stack-traces/"+stored[review][1],{**PAGE,**WINDOW,"toDate":iso(AT+1200)},scoped=True))
        for text in ("client-1",session,"client_log_rate_limit"):
            self.assertIn(text,detail)
        self.assertNotIn("private",detail)


if __name__=="__main__":
    unittest.main()
