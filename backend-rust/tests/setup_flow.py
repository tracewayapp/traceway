import unittest
from server import fresh


class Setup(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())
        self.org=self.c.register()["organizations"][0]["id"]
        self.token=self.issue()

    def issue(self):
        reply=self.c.call("POST","setup-tokens",dict(organizationId=self.org),status=201)
        self.assertTrue(reply["token"].startswith("tws_"))
        self.assertEqual(reply["prefix"],reply["token"][:12])
        return reply["token"]

    def test_decision(self):
        def read(p="plan"):
            return self.c.call("GET","setup/"+p,token=self.token)
        def submit(plan,status=200):
            return self.c.call("PUT","setup/plan",dict(projects=plan),status=status,token=self.token)
        def draft():
            return self.c.call("GET",f"setup/drafts?organizationId={self.org}")["draft"]
        self.assertEqual(set(read("session")["projects"][0]),{"id","name","framework"})
        self.assertEqual(read(),dict(status="none"))
        project=dict(name="Mobile",framework="ios",envVar="APP_TOKEN",envFile="app.env")
        submit([dict(project,uploadTokenEnvVar="VITE_KEY")],422)
        submit([project,project],422)
        submit([project])
        key=draft()["id"]
        long=b'"'+b"y"*501+b'"'
        self.assertEqual(self.c.call("POST",f"setup/drafts/{key}/reject",b'{"reason":5,"Reason":'+long+b'}',status=422),
                         dict(error="Reason must be 500 characters or fewer"))
        self.c.call("POST",f"setup/drafts/{key}/reject",b'{"reason":" Defer ","reason":5}')
        self.assertEqual(read(),dict(status="rejected",reason="Defer"))
        projects=[project,dict(name="Orders",framework="opentelemetry")]
        submit(projects)
        self.assertEqual(read(),dict(status="pending"))
        proposal=draft()
        self.assertNotEqual(proposal["id"],key)
        self.assertEqual(proposal["payload"],dict(projects=projects))
        path="setup/drafts/"+proposal["id"]+"/approve"
        decision=self.c.call("POST",path,b"{")
        self.assertEqual(read()["projects"],decision["projects"])
        self.assertEqual([p["status"] for p in decision["projects"]],["created","existing"])
        self.assertIn("sourceMapToken",decision["projects"][0])
        self.c.call("POST",path,{},status=409)
        self.assertEqual(draft()["status"],"approved")
        self.issue()
        self.c.call("GET","setup/session",token=self.token,status=401)

    def test_batch(self):
        project=dict(name="Mobile",framework="android")
        def batch(projects,status=201):
            return self.c.call("POST","projects/batch",dict(projects=projects,organizationId=self.org),status=status)
        batch([project,dict(name="Orders",framework="ios")],422)
        self.assertEqual(len(self.c.call("GET","projects")),1)
        self.assertEqual(batch([project])["projects"][0]["status"],"created")
        self.assertEqual(batch([project])["projects"][0]["status"],"existing")


if __name__=="__main__":
    unittest.main()
