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

    def test_key_order(self):
        """Setup objects carry Go's struct field order; gin.H answers are sorted."""
        reply=self.c.call("POST","setup-tokens",dict(organizationId=self.org),status=201)
        self.assertEqual(list(reply),["token","prefix","expiresAt","organizationId","backendUrl"])
        self.token=reply["token"]
        def read():
            return self.c.call("GET","setup/plan",token=self.token)
        def draft():
            return self.c.call("GET",f"setup/drafts?organizationId={self.org}")["draft"]
        fields=["name","framework","envFile","envVar","envFormat","urlEnvVar","uploadTokenEnvFile","uploadTokenEnvVar",
                "deployment"]
        project=dict(deployment=dict(instructions="push",platform="fly"),uploadTokenEnvVar="UPLOAD_KEY",
                     uploadTokenEnvFile="up.env",urlEnvVar="APP_URL",envFormat="token",envVar="APP_TOKEN",
                     envFile="app.env",framework="ios",name="Mobile")
        self.c.call("PUT","setup/plan",dict(projects=[project]),token=self.token)
        key=draft()["id"]
        self.c.call("POST",f"setup/drafts/{key}/reject",dict(reason="Later"))
        self.assertEqual(list(read()),["reason","status"])
        rejected=draft()
        self.assertEqual(list(rejected),["id","status","payload","createdAt","requestedByEmail","rejectReason",
                                         "backendUrl"])
        self.c.call("PUT","setup/plan",dict(projects=[project,dict(framework="opentelemetry",name="Orders")]),
                    token=self.token)
        proposal=draft()
        self.assertEqual(list(proposal),["id","status","payload","createdAt","requestedByEmail","backendUrl"])
        stored=proposal["payload"]["projects"]
        self.assertEqual(list(stored[0]),fields)
        self.assertEqual(list(stored[0]["deployment"]),["platform","instructions"])
        self.assertEqual(list(stored[1]),["name","framework"])
        decision=self.c.call("POST","setup/drafts/"+proposal["id"]+"/approve",{})
        item=["id","name","framework","token","sourceMapToken","backendUrl","status"]
        self.assertEqual(list(decision["projects"][0]),item)
        self.assertEqual(list(decision["projects"][1]),[k for k in item if k!="sourceMapToken"])
        approved=read()
        self.assertEqual(list(approved),["projects","status"])
        self.assertEqual(list(approved["projects"][0]),item)
        self.assertEqual(list(draft()),["id","status","payload","createdAt","requestedByEmail","backendUrl",
                                        "projects"])
        made=self.c.call("POST","projects/batch",dict(projects=[dict(name="Web",framework="react")],
                                                      organizationId=self.org),status=201)
        self.assertEqual(list(made["projects"][0]),item)


if __name__=="__main__":
    unittest.main()
