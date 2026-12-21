"""Loopback-only real probe, incident and webhook tests."""
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import queue
import statistics
import sys
import threading
import time
import unittest

from server import AT, PAGE, fresh, iso


class Endpoint(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.send_response(self.server.code)
        self.end_headers()

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        signature = "sha256="+hmac.new(b"fixture",body,hashlib.sha256).hexdigest()
        self.server.messages.put((json.loads(body), self.headers.get("X-Traceway-Signature")==signature))
        self.send_response(200)
        self.end_headers()


class Monitors(unittest.TestCase):
    def setUp(self):
        self.target = self.enterContext(HTTPServer(("127.0.0.1",0),Endpoint))
        self.target.messages = queue.Queue()
        self.target.code = 500
        threading.Thread(target=self.target.serve_forever,args=(.01,),daemon=True).start()
        self.addCleanup(self.target.shutdown)
        self.c = self.enterContext(fresh())
        self.c.register()
        self.url = f"http://127.0.0.1:{self.target.server_port}/"
        self.check = dict(name="Shop",checkType="http",intervalSeconds=3600,timeoutSeconds=3,
                          failureThreshold=2,config=dict(url=self.url))
        self.path = "synthetics/checks"

    def api(self,path,obj=None,status=200,method=None):
        return self.c.call(method or ("GET" if obj is None else "POST"),path,obj,status=status,scoped=True)

    def message(self,rule,severity):
        msg, valid = self.target.messages.get(timeout=8)
        self.assertTrue(valid)
        self.assertEqual((msg["ruleType"],msg["severity"]),(rule,severity))
        return msg

    def test_issue_notifications(self):
        channel = self.api("notification-channels",dict(name="Sink",channelType="webhook",config=dict(url=self.url,secret="fixture")),201)
        for kind in ("new_error","error_regression"):
            cfg = dict(ignorePatterns=["*skip*"]) if kind=="new_error" else {}
            self.api("notification-rules",dict(name=kind,channelId=channel["id"],ruleType=kind,config=cfg),201)
        def report(*kinds):
            rows = [dict(recordedAt=iso(time.time()),stackTrace=k+": failure") for k in kinds]
            self.c.call("POST","report",dict(collectionFrames=[dict(stackTraces=rows)]),token=self.c.ingest)
        report("SkipError","OrderError","OrderError")
        msg = self.message("new_error","critical")
        self.assertEqual(msg["subject"],"[Orders] New error: OrderError")
        digest = hashlib.sha256(b"OrderError").hexdigest()[:16]
        self.assertIn(digest,msg["body"])
        self.assertIn("/issues/"+digest,msg["url"])
        report("OrderError")
        # Go evaluates an upload after answering it. Seen after the archive, this one too would be a regression.
        time.sleep(.5)
        self.api("exception-stack-traces/archive",dict(hashes=[digest]))
        report("OrderError")
        msg = self.message("error_regression","critical")
        self.assertEqual(msg["subject"],"[Orders] Resolved error reappeared: OrderError")
        report("OrderError")
        from server import logs
        payload=logs(1)
        payload["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0].update(
            eventName="exception",attributes=[dict(key="exception.stacktrace",value=dict(stringValue="ApiError: failure"))])
        self.c.call("POST","otel/v1/logs",payload,token=self.c.ingest)
        self.assertEqual(self.message("new_error","critical")["subject"],"[Orders] New error: ApiError")
        with self.assertRaises(queue.Empty):
            self.target.messages.get(timeout=.25)

    def test_list_order(self):
        for name in ("Zulu","Alpha","Bravo"):
            channel=self.api("notification-channels",dict(name=name,channelType="webhook",config=dict(url=self.url)),201)
            self.api("notification-rules",dict(name=name,channelId=channel["id"],ruleType="check_down",config={},severity="critical"),201)
            self.api(self.path,dict(self.check,name=name,enabled=False),201)
        for key in ("channels","rules"):
            rows=self.api("notification-"+key)[key]
            self.assertEqual([r["name"] for r in rows],["Bravo","Alpha","Zulu"])
        self.assertEqual([r["channelName"] for r in rows],["Bravo","Alpha","Zulu"])
        self.assertEqual([r["name"] for r in self.api(self.path)["checks"]],["Alpha","Bravo","Zulu"])

    def test_incident(self):
        channel = dict(name="Sink",channelType="webhook",config=dict(url=self.url,secret="fixture"))
        ch = self.api("notification-channels",channel,201)
        self.assertEqual(self.api("notification-channels")["channels"],[ch])
        self.assertEqual(self.api("notification-channels/1/test",{}),dict(success=True))
        self.message("test","info")
        rule = dict(name="Uptime",channelId=ch["id"],ruleType="check_down",config={},severity="critical")
        self.assertEqual(self.api("notification-rules",rule,201)["cooldownMinutes"],15)
        self.assertEqual(self.api("notification-rules")["rules"][0]["channelName"],"Sink")
        self.assertEqual(self.api("notification-channels/1",dict(channel,name="Sink v2",enabled=True),method="PUT")["name"],"Sink v2")
        self.assertEqual(self.api("notification-rules/1",dict(rule,name="Uptime v2",enabled=True),method="PUT")["name"],"Uptime v2")
        self.assertEqual(self.api(self.path,self.check,201)["currentStatus"],"unknown")
        self.assertEqual(len(self.api(self.path)["checks"]),1)
        path=self.path+"/1"
        window=dict(fromDate=iso(AT),toDate=iso(time.time()+60),**PAGE)
        for i, status in enumerate(["unknown","down","down","up"],1):
            self.target.code = 200 if status=="up" else 500
            self.assertEqual(self.api(path+"/run",{}),{"queued":True})
            deadline=time.monotonic()+8
            while time.monotonic()<deadline:
                rows=self.api(path+"/results",window)["data"]
                if len(rows)>=i:
                    break
                time.sleep(.025)
            self.assertEqual(len(rows),i)
            self.assertEqual(rows[0]["statusCode"],self.target.code)
            detail=self.api(path)
            self.assertEqual(detail["check"]["currentStatus"],status)
            self.assertEqual(self.api("synthetics/open-count"),{"count":int(status=="down")})
            if i==2:
                self.assertIn("is down",self.message("check_down","critical")["subject"])
            if i==4:
                self.assertIn("recovered",self.message("check_down","info")["subject"])
                self.assertEqual(len(detail["incidents"]),1)
                self.assertIsNotNone(detail["incidents"][0]["resolvedAt"])
                self.assertEqual(sorted(detail["incidents"][0]),["checkId","errorMessage","id","postMortemId","projectId",
                    "resolvedAt","startedAt","statusPageId","title","updatesCount"])
                self.assertIsNone(detail["incidents"][0]["statusPageId"])
                self.assertEqual(list(detail["incidents"][0]),["id","checkId","projectId","statusPageId","title","startedAt",
                    "resolvedAt","errorMessage","updatesCount","postMortemId"])
                self.assertEqual(list(detail["check"]),["id","projectId","name","checkType","enabled","intervalSeconds",
                    "timeoutSeconds","config","failureThreshold","currentStatus","consecutiveFailures","lastRunAt",
                    "lastStateChangeAt","nextRunAt","createdAt","updatedAt"])
        for _ in range(100):
            history=self.api("notification-history",window)["data"]
            if len(history)>=2:
                break
            time.sleep(.025)
        self.assertEqual([x["status"] for x in history],["sent","sent"])
        self.assertEqual(len(self.api("notification-history",dict(**PAGE,search="sInK"))["data"]),2)
        self.assertEqual(len(self.api("notification-history",dict(**PAGE,search="absent"))["data"]),0)
        self.api(path+"/results", dict(**PAGE,status="invalid"),400)
        self.assertEqual(self.api(path+"/results",dict(**PAGE,status="down"))["pagination"]["total"],3)
        overview=self.api("synthetics/overview",{})["checks"][0]["aggregates"]
        self.assertEqual([overview[k] for k in ("total","up","down","missed")],[4,1,3,0])
        self.assertGreaterEqual(overview["avgLatencyMs"],0)
        self.assertEqual(list(overview),["total","up","down","missed","avgLatencyMs"])
        series=self.api(path+"/series",dict(intervalMinutes=7))["series"]
        self.assertEqual(sum(r["total"] for r in series),4)
        self.assertEqual(sum(r["up"] for r in series),1)
        self.assertTrue(all(r["maxLatencyMs"]>=r["avgLatencyMs"] for r in series))
        self.assertEqual(list(series[0]),["bucket","total","up","missed","avgLatencyMs","maxLatencyMs"])
        self.assertEqual(self.api("synthetics/checks/999/series",{}),dict(series=[]))
        self.api("synthetics/overview",dict(fromDate="bad"),400)
        self.assertFalse(self.api("notification-rules/1/toggle",{"enabled":False})["enabled"])
        self.assertIsNotNone(self.api("notification-rules/1/snooze",{"durationMinutes":30})["snoozedUntil"])
        stored=self.api("notification-rules")["rules"][0]["updatedAt"]
        time.sleep(.01)
        self.assertEqual(self.api("notification-rules/1/toggle",{})["updatedAt"],stored)
        stored=self.api("notification-rules")["rules"][0]["updatedAt"]
        time.sleep(.01)
        self.assertEqual(self.api("notification-rules/1/snooze",{"durationMinutes":0})["updatedAt"],stored)
        for resource in ["notification-rules/1","notification-channels/1",path]:
            self.assertEqual(self.api(resource,method="DELETE"),{"deleted":True})

    def test_validation(self):
        for key,val in [("intervalSeconds",29),("timeoutSeconds",121),("failureThreshold",0),
                        ("name"," "),("config",dict(url="invalid"))]:
            self.api(self.path,{**self.check,key:val},422)
        for body,reason in [(dict(name="x"),"Check type must be one of: http, tcp, browser."),
                            (dict(name="x",checkType="ftp",intervalSeconds=5),"Check type must be one of: http, tcp, browser."),
                            ({**self.check,"config":None,"intervalSeconds":None},"Interval must be between 30 seconds and 24 hours."),
                            ({k:v for k,v in self.check.items() if k!="config"},"Check configuration is required."),
                            ({**self.check,"config":None},"URL is required.")]:
            self.assertEqual(self.api(self.path,body,422)["error"],reason)
        self.api(self.path,{**self.check,"enabled":False},201)
        self.api(self.path+"/1/run",{})
        self.api(self.path+"/1/run",{},422)
        self.assertEqual(self.api(self.path+"/1",{**self.check,"name":"Renamed"},method="PUT")["name"],"Renamed")

    def bench(self):
        self.api(self.path,{**self.check,"enabled":False},201)
        timings=[]
        for i in range(110):
            start=time.perf_counter_ns()
            self.assertEqual(len(self.api(self.path)["checks"]),1)
            if i>=10:
                timings.append((time.perf_counter_ns()-start)/1000)
        print(statistics.median(timings),sorted(timings)[94])


if __name__=="__main__":
    if "--bench" in sys.argv:
        Monitors("bench").debug()
    else:
        unittest.main()
