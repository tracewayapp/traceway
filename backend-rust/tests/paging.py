"""Drive real page creation through the issue and monitor event paths."""
import time
import unittest
from datetime import datetime, timezone
from zoneinfo import ZoneInfo
from server import PAGE, fresh, iso


def setup(c,org):
    def send(path,body):
        return c.call("POST",path,body,status=201,scoped=True)
    policy=dict(name="Night",definition=dict(steps=[dict(delayMinutes=2,targets=[dict(type="user",id=1)])],repeatCount=1))
    send(f"organizations/{org}/escalation-policies",policy)
    send("notification-channels",dict(name="Page",channelType="escalation",config=dict(policyId=1)))
    send("notification-rules",dict(name="Errors",channelId=1,ruleType="new_error",config={}))
    c.call("POST","report",dict(collectionFrames=[dict(stackTraces=[
        dict(recordedAt=iso(time.time()),stackTrace="OrderError: failure")])]),token=c.ingest)
    for _ in range(100):
        if c.call("GET","pages/open-count",scoped=True)["count"]==1:
            return
        time.sleep(.05)
    raise AssertionError("no open page")


class Paging(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())
        self.org=self.c.register()["organizations"][0]["id"]
        self.root=f"organizations/{self.org}/"

    def api(self,path,obj=None,method=None,status=200):
        return self.c.call(method or ("GET" if obj is None else "POST"),path,obj,status=status,scoped=True)

    def test_channel(self):
        policy = dict(name="Primary",definition=dict(urgency="high",steps=[
            dict(delayMinutes=2,targets=[dict(type="user",id=1)])]))
        self.api(self.root+"escalation-policies",policy,status=201)
        channel = self.api("notification-channels",dict(name="Duty",channelType="escalation",
            config=dict(policyId=1)),status=201)
        test = f'notification-channels/{channel["id"]}/test'
        self.api(test,{})
        self.api(test,{},status=422)
        page, = self.api("pages",PAGE)["data"]
        self.assertEqual(page["urgency"],"high")
        self.assertEqual(page["ruleType"],"test")
        path = f'pages/{page["id"]}/'
        self.api(path+"acknowledge",{})
        self.api(test,{},status=422)
        self.api(path+"resolve",{})
        self.api(test,{})
        self.assertEqual(self.api("pages/open-count")["count"],1)

    def test_schedule(self):
        self.api(self.root+"teams",dict(name="Primary",memberUserIds=[1],projectIds=[self.c.project]),status=201)
        root=self.root+"schedules"
        layer=dict(name="Day",rotationType="daily",rotationStart="2024-01-01",handoffTime="09:00",userIds=[1],
                   restrictions=[dict(type="daily",startTime="09:00",endTime="17:00")])
        data=dict(name="Core",teamId=1,timezone="America/New_York",definition=dict(layers=[layer]))
        self.api(root,data,status=201)
        self.assertEqual(self.api(root)["schedules"][0]["timezone"],"America/New_York")
        path=root+"/1"
        self.assertEqual(self.api(path)["schedule"]["definition"]["schemaVersion"],1)
        self.api(path+"/overrides",dict(userId=1,startAt="2026-03-08T14:00:00Z",endAt="2026-03-08T16:00:00Z"),status=201)
        timeline=self.api(path+"/timeline?from=2026-03-07T00:00:00Z&to=2026-03-09T00:00:00Z")
        self.assertEqual([s["start"] for s in timeline["layers"][0]["shifts"]],["2026-03-07T14:00:00Z","2026-03-08T13:00:00Z"])
        self.assertEqual([s["isOverride"] for s in timeline["final"]],[False,False,True,False])
        self.assertEqual(timeline["final"][-1]["end"],"2026-03-08T21:00:00Z")
        self.api(path+"/overrides/1",method="DELETE")
        layer.update(rotationType="weekly",handoffDay=2,restrictions=[])
        self.api(path,data,"PUT")
        self.assertEqual(self.api("oncall/current")["oncall"][0]["userId"],1)
        self.api(path+"/timeline?from=2026-01-01T00:00:00Z&to=2026-05-01T00:00:00Z",status=400)
        policies = self.root+"escalation-policies"
        for index,kind in enumerate(("team","schedule"),1):
            policy=dict(name="Night",definition=dict(steps=[dict(delayMinutes=2,targets=[dict(type=kind,id=1)])],repeatCount=1))
            self.api(policies,policy,status=201)
            team_error = self.api(self.root+"teams/1",method="DELETE",status=422)
            self.assertIn("Night",team_error["error"])
            if kind=="schedule":
                self.assertIn("Night",self.api(path,method="DELETE",status=422)["error"])
            self.api(policies+"/"+str(index),method="DELETE")
        self.api(path,method="DELETE")

    def test_handoffs_follow_the_host_timezones(self):
        # Zones whose rules changed in 2026: a table built into the binary goes stale, the host's does not.
        self.api(self.root+"teams",dict(name="Primary",memberUserIds=[1],projectIds=[]),status=201)
        for zone in ("America/Vancouver","America/Winnipeg","Africa/Casablanca","Europe/Berlin"):
            with self.subTest(zone=zone):
                layer=dict(name="Day",rotationType="daily",rotationStart="2024-01-01",handoffTime="09:00",userIds=[1],
                           restrictions=[dict(type="daily",startTime="09:00",endTime="17:00")])
                made=self.api(self.root+"schedules",dict(name=zone,teamId=1,timezone=zone,definition=dict(layers=[layer])),status=201)
                path=self.root+"schedules/"+str((made.get("schedule") or made)["id"])
                timeline=self.api(path+"/timeline?from=2026-12-20T00:00:00Z&to=2026-12-23T00:00:00Z")
                handoff=datetime(2026,12,21,9,tzinfo=ZoneInfo(zone)).astimezone(timezone.utc)
                self.assertIn(handoff.strftime("%Y-%m-%dT%H:%M:%SZ"),[s["start"] for s in timeline["layers"][0]["shifts"]])

    def test_team(self):
        self.assertIsNone(self.api("oncall/current")["team"])
        root=self.root+"teams"
        team=dict(name="Core",description="Primary",memberUserIds=[1],projectIds=[self.c.project])
        self.assertEqual(self.api(root,team,status=201)["id"],1)
        self.assertEqual(self.api(root)["teams"][0]["members"][0]["email"],"owner@example.com")
        self.api(root+"/1",dict(name="SRE"),"PUT")
        self.api(root+"/1/members",dict(userIds=[1]),"PUT")
        self.api(root+"/1/projects",dict(projectIds=[self.c.project]),"PUT")
        self.assertEqual(self.api("oncall/current")["team"]["name"],"SRE")
        self.assertEqual(self.api(self.root+"oncall/now")["teams"][0]["team"]["memberCount"],1)
        self.api(root+"/1","", "DELETE")
        self.assertIsNone(self.api("oncall/current")["team"])
        root=self.root+"escalation-policies"
        policy=dict(name="Night",definition=dict(steps=[dict(delayMinutes=2,targets=[dict(type="user",id=1)])],repeatCount=1))
        self.api(root,policy,status=201)
        policy["name"]="Urgent"
        self.api(root+"/1",policy,"PUT")
        self.assertEqual(self.api(root),self.api("escalation-policies"))
        self.assertEqual(self.api(root)["policies"][0]["name"],"Urgent")
        self.api(root+"/1",method="DELETE")

    def test_contacts(self):
        self.assertEqual(self.api("contact-methods"),dict(methods=[],smsEnabled=False))
        self.api("contact-methods",dict(methodType="email",config=dict(email="owner@example.com")),status=201)
        self.assertTrue(self.api("contact-methods/1/test",{})["success"])
        chain=dict(high=[dict(contactMethodId=1,delayMinutes=0)],low=[])
        self.api("user-notification-rules",chain,"PUT")
        self.assertEqual(self.api("user-notification-rules")["high"][0]["contactMethodId"],1)
        self.assertFalse(self.api("contact-methods/1",dict(enabled=False),"PUT")["enabled"])
        self.api("contact-methods/1",method="DELETE")
        self.assertEqual(self.api("user-notification-rules")["high"],[])

    def test_contact_config(self):
        for kind,config,reason in [
            ("email","x","Invalid email configuration."),
            ("email",dict(email=5),"Invalid email configuration."),
            ("email",dict(email="bad"),"The email address is not valid."),
            ("email",dict(email="a"*250+"@example.com"),"The email address is too long."),
            ("slack",None,"Slack webhook URL is required"),
            ("slack",[],"invalid slack config: "),
            ("telegram",dict(botToken=1),"invalid telegram config: "),
            ("pushover",dict(priority=1.5),"invalid pushover config: "),
            ("webhook",{},"Method type must be one of: email, slack, pushover, telegram, sms.")]:
            with self.subTest(kind=kind,config=config):
                self.assertEqual(self.api("contact-methods",dict(methodType=kind,config=config),status=422)["error"][:len(reason)],reason)
        self.assertEqual(self.api("contact-methods",dict(methodType="slack"),status=422)["error"],
                         "Slack webhook URL is required")
        self.assertEqual(self.api("contact-methods",dict(methodType="email",config=None,enabled=None),status=201)["config"],{})
        self.assertEqual(self.api("contact-methods",dict(methodType="email"),status=422)["error"],"You already have this contact method.")
        self.api("contact-methods",dict(methodType="email",config=dict(email="second@example.com")),status=201)
        self.assertEqual([m["config"] for m in self.api("contact-methods")["methods"]],[{},dict(email="second@example.com")])
        self.assertEqual(self.api("contact-methods/2",dict(methodType="slack"),"PUT",422)["error"],"Slack webhook URL is required")
        self.assertEqual(self.api("contact-methods/2",dict(config="x"),"PUT",422)["error"],"Invalid email configuration.")
        self.assertEqual(self.api("contact-methods/2",dict(methodType=None,config=None),"PUT")["config"],dict(email="second@example.com"))

    def test_pages(self):
        setup(self.c,self.org)
        self.api(self.root+"escalation-policies/1",method="DELETE",status=422)
        page=self.api("pages",dict(PAGE,status="active"))["data"][0]
        self.assertEqual((page["status"],page["urgency"],page["issueHash"]),("open","high","cf9aa7fc19b41ca6"))
        for _ in range(100):
            detail=self.api("pages/1")
            if detail["notifications"] and detail["notifications"][0]["status"]=="sent":
                break
            time.sleep(.05)
        self.assertEqual(detail["notifications"][0]["status"],"sent")
        self.assertEqual(detail["users"]["1"],"Owner")
        self.assertEqual(self.api(self.root+"overview/pages",PAGE)["openPagesCount"],1)
        self.assertEqual(self.api("pages/for-issues",dict(hashes=[page["issueHash"]]))["count"],1)
        self.api("pages/1/acknowledge",{})
        self.api("pages/1/acknowledge",{},status=409)
        self.assertEqual(self.api("pages/1")["page"]["acknowledgedByName"],"Owner")
        self.assertEqual(self.api("pages/bulk-acknowledge",dict(ids=[1]))["acknowledged"],0)
        self.assertTrue(self.api("pages/1/resolve",dict(archiveIssue=True))["archivedIssue"])
        self.assertEqual(self.api("pages/bulk-resolve",dict(ids=[1]))["resolved"],0)
        self.assertEqual(self.api("pages/open-count")["count"],0)
        self.assertEqual(self.api(self.root+"overview/pages",dict(PAGE,status=""))["data"],[])
        self.assertEqual(len(self.api(self.root+"overview/pages",dict(PAGE,status=None,search=None,fromDate=None))["data"]),0)
        self.assertEqual(len(self.api(self.root+"overview/pages",dict(PAGE,status="resolved"))["data"]),1)
        self.assertEqual(len(self.api("pages",PAGE)["data"]),1)

    def test_keys(self):
        keys=lambda o:set(o) if isinstance(o,dict) else set(o.split(","))
        self.assertEqual(keys(self.api("oncall/current")),keys("oncall,schedules,team"))
        setup(self.c,self.org)
        page_keys=("id,organizationId,projectId,policyId,policySnapshot,ruleId,ruleName,ruleType,subject,body,url,"
            "severity,urgency,status,eventCount,lastEventAt,escalationLevel,repeatIteration,nextEscalationAt,"
            "lastEscalatedAt,acknowledgedBy,acknowledgedVia,acknowledgedAt,resolvedBy,resolvedAt,createdAt,updatedAt,issueHash")
        self.assertEqual(keys(self.api("pages",PAGE)["data"][0]),keys(page_keys))
        self.api("pages/1/acknowledge",{})
        detail=self.api("pages/1")
        self.assertEqual(keys(detail),keys("notifications,page,users"))
        self.assertEqual(keys(detail["page"]),keys(page_keys+",acknowledgedByName"))
        overview=self.api(self.root+"overview/pages",dict(PAGE,status=""))
        self.assertEqual(keys(overview),keys("data,openPagesCount,pagination"))
        self.assertEqual(keys(overview["data"][0]),keys(page_keys+",acknowledgedByName,projectName"))
        self.assertEqual(keys(self.api("pages/1/resolve",{})),keys("archivedIssue,message"))
        self.assertEqual(keys(self.api("pages/bulk-resolve",dict(ids=[1])) ),keys("archivedIssues,resolved"))
        self.assertEqual(keys(self.api("notification-channels")["channels"][0]),
            keys("id,projectId,name,channelType,config,enabled,createdBy,createdAt,updatedAt"))
        self.assertEqual(keys(self.api("notification-rules")["rules"][0]),keys("id,projectId,channelId,name,ruleType,config,"
            "enabled,cooldownMinutes,severity,snoozedUntil,createdBy,createdAt,updatedAt,channelName,channelType"))
        self.api(self.root+"teams",dict(name="Core",memberUserIds=[1],projectIds=[self.c.project]),status=201)
        team_keys="id,organizationId,name,description,createdAt,updatedAt,memberCount,projectCount,scheduleCount"
        self.assertEqual(keys(self.api(self.root+"teams")["teams"][0]),keys(team_keys+",members,projects"))
        layer=dict(name="Day",rotationType="daily",rotationStart="2024-01-01",handoffTime="09:00",userIds=[1])
        self.api(self.root+"schedules",dict(name="Core",teamId=1,timezone="UTC",definition=dict(layers=[layer])),status=201)
        self.assertEqual(keys(self.api(self.root+"schedules/1")),keys("overrides,schedule"))
        timeline=self.api(self.root+"schedules/1/timeline?from=2026-03-07T00:00:00Z&to=2026-03-09T00:00:00Z")
        self.assertEqual(keys(timeline),keys("final,from,layers,schedule,to,users"))
        self.assertEqual(keys(timeline["users"]),keys("1"))
        now=self.api(self.root+"oncall/now")["teams"][0]
        self.assertEqual(keys(now["team"]),keys(team_keys))
        self.assertEqual(keys(now["schedules"][0]),keys("id,name,oncall,until,nextUp,nextAt"))
        self.assertEqual(keys(now["schedules"][0]["oncall"][0]),keys("userId,name,email"))
        current=self.api("oncall/current")
        self.assertEqual((keys(current),keys(current["team"]),keys(current["schedules"][0]),keys(current["oncall"][0])),
            tuple(map(keys,("team,schedules,oncall","id,organizationId,name,description,createdAt,updatedAt","id,name","userId,name,email"))))


if __name__=="__main__":
    unittest.main()
