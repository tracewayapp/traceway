"""Drive real page creation through the issue and monitor event paths."""
import time
import unittest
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
        self.api("contact-methods",dict(methodType="email",config=dict(recipients=["owner@example.com"])),status=201)
        self.assertTrue(self.api("contact-methods/1/test",{})["success"])
        chain=dict(high=[dict(contactMethodId=1,delayMinutes=0)],low=[])
        self.api("user-notification-rules",chain,"PUT")
        self.assertEqual(self.api("user-notification-rules")["high"][0]["contactMethodId"],1)
        self.assertFalse(self.api("contact-methods/1",dict(enabled=False),"PUT")["enabled"])
        self.api("contact-methods/1",method="DELETE")
        self.assertEqual(self.api("user-notification-rules")["high"],[])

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


if __name__=="__main__":
    unittest.main()
