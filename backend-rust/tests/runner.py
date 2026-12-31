"""Remote runner protocol. Only synthetic outcomes are submitted. No script is executed."""
import base64
import secrets
import unittest
from urllib.parse import urlencode

from server import PAGE, fresh


class Runner(unittest.TestCase):
    def setUp(self):
        self.secret=secrets.token_hex(32)
        self.check=dict(name="Browser",checkType="browser",intervalSeconds=3600,timeoutSeconds=15,
                        failureThreshold=1,config=dict(script="// fixture",env={"NAME":"Shop"}))
        self.base="synthetics/checks"

    def runner(self,path,body,name="west",status=200):
        return self.c.call("POST","runners/"+path,body,status=status,token=self.secret,
                           headers={"X-Traceway-Runner-Name":name,"X-Traceway-Runner-Version":"test"})

    def test_disabled(self):
        self.c=self.enterContext(fresh(SYNTHETICS_RUNNER_SECRET=self.secret))
        self.c.register()
        self.runner("poll",{},status=403)
        self.c.call("POST",self.base,self.check,scoped=True,status=422)

    def test_delete_down(self):
        self.down(False)

    def test_snoozed_recovery(self):
        self.down(True)

    def down(self,recover):
        c=self.c=self.enterContext(fresh(SYNTHETICS_RUNNER_SECRET=self.secret,SYNTHETICS_BROWSER_MODE="remote",
                                         HEALTH_DEEP_TOKEN="test-operator-key"))
        org=c.register()["organizations"][0]["id"]
        def create(path,**data):
            return c.call("POST",path,data,scoped=True,status=201)["id"]
        policy=create(f"organizations/{org}/escalation-policies",name="Primary",definition=dict(
            steps=[dict(delayMinutes=2,targets=[dict(type="user",id=1)])],repeatCount=1))
        channel=create("notification-channels",name="Page",channelType="escalation",config=dict(policyId=policy))
        rule=create("notification-rules",name="Uptime",channelId=channel,ruleType="check_down",config={},severity="critical")
        path=self.base+"/"+str(create(self.base,**self.check))
        c.call("POST",path+"/run",{},scoped=True)
        job,=self.runner("poll",dict(maxJobs=10))["jobs"]
        self.assertEqual(self.runner("results/"+str(job["runId"]),dict(status="down",errorMessage="fail")),{"accepted":True})
        incident,=c.call("GET",path,scoped=True)["incidents"]
        doc=create("post-mortems",title="Review",incidentId=incident["id"])
        self.assertEqual(c.call("GET",path,scoped=True)["incidents"][0]["postMortemId"],doc)
        health=c.call("GET","health/deep",token="test-operator-key")["synthetics"]
        self.assertEqual((health["runnersOnline"],health["checksDown"],health["executedTotal"]),(1,1,1))
        self.assertEqual(len(c.call("POST","pages",{**PAGE,"status":"active"},scoped=True)["data"]),1)
        def history():
            return [(row["status"],row["channelType"],row["ruleType"]) for row in
                    c.call("POST","notification-history",PAGE,scoped=True)["data"]]
        self.assertEqual(history(),[("sent","escalation","check_down")])
        if recover:
            c.call("POST",f"notification-rules/{rule}/snooze",dict(durationMinutes=30),scoped=True)
            c.call("POST",path+"/run",{},scoped=True)
            job,=self.runner("poll",dict(maxJobs=10))["jobs"]
            self.assertTrue(self.runner("results/"+str(job["runId"]),dict(status="up"))["accepted"])
            self.assertEqual(history(),[("sent","escalation","check_down")])
        else:
            c.call("DELETE",path,scoped=True)
        self.assertEqual(c.call("POST","pages",{**PAGE,"status":"active"},scoped=True)["data"],[])

    def test_remote(self):
        c=self.c=self.enterContext(fresh(SYNTHETICS_RUNNER_SECRET=self.secret,SYNTHETICS_BROWSER_MODE="remote"))
        org=c.register()["organizations"][0]["id"]
        c.call("PUT",f"organizations/{org}/agent-access",dict(agentWriteEnabled=True))
        pat=c.call("POST","personal-access-tokens",dict(name="runner test",scope="write",expiresInDays=1),status=201)["token"]
        c.call("POST",self.base,self.check,scoped=True,status=403,token=pat)
        c.call("POST","runners/poll",{},token=c.ingest,status=401)
        self.runner("results/bad",{},status=400)
        self.runner("results/1",dict(status="missed"),status=422)
        self.assertEqual(self.runner("results/12345",dict(status="up")),{"accepted":False})
        c.call("POST",self.base,dict(self.check,config=dict(script=" ")),scoped=True,status=422)
        check=c.call("POST",self.base,self.check,scoped=True,status=201)
        path=self.base+"/"+str(check["id"])
        for status in ("down","up"):
            c.call("POST",path+"/run",{},scoped=True)
            job,=self.runner("poll",dict(maxJobs=10))["jobs"]
            self.assertEqual(job,dict(runId=job["runId"],checkId=check["id"],timeoutSeconds=15,**self.check["config"]))
            result="results/"+str(job["runId"])
            payload=dict(status=status,latencyMs=23.5,errorMessage="fail" if status=="down" else "",
                         outputTail="x"*18000+"end",screenshotBase64=base64.b64encode(b"fixture").decode())
            for owner,accepted in [("east",False),("west",True),("west",False)]:
                self.assertEqual(self.runner(result,payload,owner),{"accepted":accepted})
            rows=c.call("POST",path+"/results",PAGE,scoped=True)["data"]
            self.assertEqual(len(rows),1 if status=="down" else 2)
            row=rows[0]
            self.assertEqual((row["executedBy"],row["status"],row["latencyMs"]),("west",status,23.5))
            def read(kind,key,status=200):
                return c.call("GET","synthetics/"+kind+"?"+urlencode({"key":key}),scoped=True,status=status)
            if status=="down":
                self.assertEqual(read("output",row["outputKey"]),b"x"*(16384-3)+b"end")
                self.assertEqual(read("screenshot",row["screenshotKey"]),b"fixture")
                read("output",row["screenshotKey"],400)
                read("screenshot","synthetics/other/1.png",400)
                read("output","synthetics/"+c.project+"/../test.log",400)
            else:
                self.assertFalse(row.get("outputKey"))
                self.assertFalse(row.get("screenshotKey"))
            detail=c.call("GET",path,scoped=True)
            self.assertEqual(detail["check"]["currentStatus"],status)
            self.assertEqual(len(detail["incidents"]),1)
            self.assertEqual(bool(detail["incidents"][0].get("resolvedAt")),status=="up")


if __name__=="__main__":
    unittest.main()
