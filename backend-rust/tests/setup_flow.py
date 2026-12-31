from contextlib import closing
import sqlite3
import unittest
from server import REGISTRATION, fresh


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
        self.c.call("POST",f"setup/drafts/{key}/reject",dict(reason=5),status=400)
        self.assertEqual(self.c.call("POST",f"setup/drafts/{key}/reject",dict(reason="y"*501),status=422),
                         dict(error="Reason must be 500 characters or fewer"))
        self.c.call("POST",f"setup/drafts/{key}/reject",dict(reason=" Defer "))
        self.assertEqual(read(),dict(status="rejected",reason="Defer"))
        projects=[project,dict(name="Orders",framework="opentelemetry")]
        submit(projects)
        self.assertEqual(read(),dict(status="pending"))
        proposal=draft()
        self.assertNotEqual(proposal["id"],key)
        self.assertEqual(proposal["payload"],dict(projects=projects))
        path="setup/drafts/"+proposal["id"]+"/approve"
        decision=self.c.call("POST",path)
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
        # A name given twice is one project, as in Go.
        web=dict(name=" Web ",framework="react")
        made=batch([web,web])["projects"]
        self.assertEqual([p["status"] for p in made],["created","existing"])
        self.assertEqual(made[0]["id"],made[1]["id"])
        batch([],422)
        batch([project]*21,422)

    def test_a_read_only_project_keeps_its_tokens(self):
        c,hidden=self.c,"read-only-hidden-token"
        root=f"organizations/{self.org}/"
        with closing(sqlite3.connect(c.directory/"traceway.db")) as db,db:
            user=db.execute("""INSERT INTO users(name,email,password,created_at)
                SELECT 'Other','other@example.com',password,created_at FROM users""").lastrowid
            db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                SELECT organization_id,?,'user',created_at FROM organization_users""",(user,))
        login=c.call("POST","login",dict(REGISTRATION,email="other@example.com"))["token"]
        phone=dict(name="Phone",framework="ios")
        batch=dict(projects=[phone],organizationId=self.org)
        made,=c.call("POST","projects/batch",batch,status=201)["projects"]
        setup=c.call("POST","setup-tokens",dict(organizationId=self.org),status=201,token=login)["token"]
        def approve():
            c.call("PUT","setup/plan",dict(projects=[phone]),token=setup)
            draft=c.call("GET",f"setup/drafts?organizationId={self.org}")["draft"]
            return "setup/drafts/"+draft["id"]+"/approve"
        c.call("POST",approve(),token=login)
        read=lambda: c.call("GET","setup/plan",token=setup)["projects"][0]
        self.assertEqual(read()["token"],made["token"])
        c.call("PUT",f"{root}members/{user}/project-roles/{made['id']}",dict(role="readonly"))
        self.assertEqual((read()["token"],"sourceMapToken" in read()),(hidden,False))
        draft=c.call("GET",f"setup/drafts?organizationId={self.org}",token=login)["draft"]
        self.assertEqual(draft["projects"][0]["token"],hidden)
        refused=dict(error="Your role in project Phone is read-only")
        self.assertEqual(c.call("POST","projects/batch",batch,token=login,status=403),refused)
        self.assertEqual(c.call("POST",approve(),token=login,status=403),refused)

    def test_fields(self):
        """Setup objects have these fields and no others."""
        reply=self.c.call("POST","setup-tokens",dict(organizationId=self.org),status=201)
        self.assertEqual(set(reply),{"token","prefix","expiresAt","organizationId","backendUrl"})
        self.token=reply["token"]
        def read():
            return self.c.call("GET","setup/plan",token=self.token)
        def draft():
            return self.c.call("GET",f"setup/drafts?organizationId={self.org}")["draft"]
        fields={"name","framework","envFile","envVar","envFormat","urlEnvVar","uploadTokenEnvFile","uploadTokenEnvVar",
                "deployment"}
        project=dict(deployment=dict(instructions="push",platform="fly"),uploadTokenEnvVar="UPLOAD_KEY",
                     uploadTokenEnvFile="up.env",urlEnvVar="APP_URL",envFormat="token",envVar="APP_TOKEN",
                     envFile="app.env",framework="ios",name="Mobile")
        self.c.call("PUT","setup/plan",dict(projects=[project]),token=self.token)
        key=draft()["id"]
        self.c.call("POST",f"setup/drafts/{key}/reject",dict(reason="Later"))
        self.assertEqual(set(read()),{"reason","status"})
        rejected=draft()
        self.assertEqual(set(rejected),{"id","status","payload","createdAt","requestedByEmail","rejectReason",
                                         "backendUrl"})
        self.c.call("PUT","setup/plan",dict(projects=[project,dict(framework="opentelemetry",name="Orders")]),
                    token=self.token)
        proposal=draft()
        self.assertEqual(set(proposal),{"id","status","payload","createdAt","requestedByEmail","backendUrl"})
        stored=proposal["payload"]["projects"]
        self.assertEqual(set(stored[0]),fields)
        self.assertEqual(set(stored[0]["deployment"]),{"platform","instructions"})
        self.assertEqual(set(stored[1]),{"name","framework"})
        decision=self.c.call("POST","setup/drafts/"+proposal["id"]+"/approve",{})
        item={"id","name","framework","token","sourceMapToken","backendUrl","status"}
        self.assertEqual(set(decision["projects"][0]),item)
        self.assertEqual(set(decision["projects"][1]),item-{"sourceMapToken"})
        approved=read()
        self.assertEqual(set(approved),{"projects","status"})
        self.assertEqual(set(approved["projects"][0]),item)
        self.assertEqual(set(draft()),{"id","status","payload","createdAt","requestedByEmail","backendUrl",
                                        "projects"})
        made=self.c.call("POST","projects/batch",dict(projects=[dict(name="Web",framework="react")],
                                                      organizationId=self.org),status=201)
        self.assertEqual(set(made["projects"][0]),item)


if __name__=="__main__":
    unittest.main()
