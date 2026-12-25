import queue
import re
import unittest
import channels
from server import REGISTRATION, fresh


class Accounts(unittest.TestCase):
    receiver = channels.Channels.receiver
    def setUp(self):
        self.mail = self.receiver(channels.TCPServer, channels.Mail)
        self.c = self.enterContext(fresh(SMTP_ENABLED="true", SMTP_HOST="127.0.0.1",
            SMTP_PORT=str(self.mail.server_address[1]),SMTP_FROM="test@example.com"))
        self.bundle = self.c.register()
        self.org = self.bundle["organizations"][0]["id"]

    def link(self, path):
        msg = self.mail.messages.get(timeout=5)
        plain = msg.get_body(("plain",)).get_content()
        return re.search(path+r"\?token=([a-zA-Z0-9_-]+)",plain).group(1)

    def test_password(self):
        c = self.c
        request = dict(email=REGISTRATION["email"])
        a = c.call("POST","forgot-password",dict(email="absent@example.com"))
        self.assertEqual(a,c.call("POST","forgot-password",request))
        link = "password-reset/"+self.link("reset-password")
        self.assertEqual(c.call("GET",link),dict(request,valid=True))
        c.call("POST",link,dict(password="short"),status=400)
        password = dict(password="updated-passphrase")
        c.call("POST",link,password)
        self.assertEqual(c.call("GET",link),dict(valid=False))
        c.call("POST",link,password,status=400)
        c.call("POST","login",REGISTRATION,status=401)
        self.assertTrue(c.call("POST","login",dict(request,**password))["token"])

    def test_one_reset_an_hour(self):
        request = dict(email=REGISTRATION["email"])
        self.c.call("POST","forgot-password",request)
        link = "password-reset/"+self.link("reset-password")
        self.c.call("POST","forgot-password",request)
        with self.assertRaises(queue.Empty):
            self.mail.messages.get(timeout=1)
        self.assertTrue(self.c.call("GET",link)["valid"],"the first link is still good")

    def test_membership(self):
        c = self.c
        root = f"organizations/{self.org}/"
        settings = root+"settings"
        c.call("PUT",settings,dict(timezone="Nowhere/Zone"),status=400)
        c.call("PUT",settings,dict(timezone="Europe/Paris"))
        self.assertEqual(c.call("GET",settings)["organization"]["timezone"],"Europe/Paris")
        invitations = root+"invitations"
        user = dict(email="new@example.com",role="user")
        def invite():
            c.call("POST",invitations,user,status=201)
            return "invitations/"+self.link("accept-invitation")
        link = invite()
        c.call("POST",invitations,user,status=409)
        pending, = c.call("GET",invitations)
        self.assertNotIn("token",pending)
        self.assertEqual(c.call("GET",settings)["invitations"][0]["id"],pending["id"])
        self.assertEqual(list(c.call("GET",settings)),["organization","members","invitations","userRole","agentWriteEnabled"])
        self.assertEqual(list(pending),["id","organizationId","email","role","invitedBy","inviterName","status","expiresAt","createdAt"])
        self.assertEqual(list(c.call("GET",settings)["invitations"][0]),list(pending))
        c.call("DELETE",invitations+"/"+str(pending["id"]))
        c.call("GET",link,status=404)
        link = invite()
        self.assertFalse(c.call("GET",link)["existsAsUser"])
        account = c.call("POST",link+"/accept",dict(name="Jo",password="sample-passphrase"),status=201)
        c.call("GET",link,status=410)
        token = account["token"]
        member = root+"members/"+str(account["user"]["id"])
        c.call("GET",settings,token=token,status=403)
        c.call("DELETE",member)
        self.assertEqual(c.call("GET","projects",token=token),[])
        link = invite()
        self.assertTrue(c.call("GET",link)["existsAsUser"])
        c.call("POST",link+"/accept-existing",status=403)
        c.call("POST",link+"/accept-existing",token=token)
        c.call("DELETE",member)
        invite()
        item, = c.call("GET","me/invitations",token=token)["invitations"]
        self.assertNotIn("token",item)
        joined = c.call("POST","me/invitations/"+str(item["id"])+"/accept",token=token)
        self.assertEqual(joined["organizationId"],self.org)

    def test_project(self):
        def project(method,body,status=200):
            return self.c.call(method,"projects",body,scoped=True,status=status)
        data = dict(name="Shop",framework="react",aiFlaggedTerms=[" Warn ","warn"],aiFlaggedLanguages=["ES","es"],
                    healthcheckPaths=[" /up ", "/status*"],profileLabelAllowlist=["endpoint","db.id","db.id"])
        project("PUT",dict(data,healthcheckPaths=["/*"]),422)
        project("PUT",dict(data,aiFlaggedLanguages=["zzz"]),422)
        row = project("PUT",data)
        self.assertEqual(row["healthcheckPaths"],["/up","/status*"])
        self.assertEqual(row["profileLabelAllowlist"],["db.id"])
        self.assertEqual(row["aiFlaggedTerms"],["warn"])
        self.assertEqual(row["aiFlaggedLanguages"],["es"])
        project("DELETE",dict(name="Wrong"),422)
        project("DELETE",dict(name="Shop"))
        self.assertEqual(self.c.call("GET","projects"),[])

    def test_fields(self):
        """Account objects have these fields and no others."""
        c = self.c
        project = ["id", "name", "token", "framework", "organizationId", "createdAt", "sourceMapToken",
                   "dropHealthyHealthchecks", "healthcheckPaths", "profileLabelAllowlist", "aiFlaggedTerms",
                   "aiFlaggedLanguages", "backendUrl", "role"]
        def check(row, fields):
            self.assertLessEqual(set(row), set(fields))
            self.assertLessEqual(set(fields)-{"sourceMapToken"}, set(row))
        created = c.call("POST", "projects", dict(name="Web", framework="react"), status=201, scoped=True)
        self.assertIn("sourceMapToken", created)
        check(created, project)
        for row in c.call("GET", "projects"):
            check(row, project)
        check(c.call("PUT", "projects", dict(name="Orders", framework="opentelemetry"), scoped=True), project)
        organization = ["id", "name", "role", "timezone"]
        login = c.call("POST", "login", dict(email=REGISTRATION["email"], password=REGISTRATION["password"]))
        self.assertEqual(set(login), {"token", "user", "projects", "organizations"})
        scoped = c.call("POST", "login", dict(email=REGISTRATION["email"], password=REGISTRATION["password"],
                                              scope="traceway:read"))
        self.assertEqual(set(scoped), {"token", "refreshToken", "expiresIn", "user", "projects", "organizations"})
        bundle = c.call("GET", "me/login-bundle")
        self.assertEqual(set(bundle), {"token", "user", "projects", "organizations"})
        self.assertEqual(set(bundle["user"]), {"id", "email", "name", "createdAt"})
        for row in bundle["projects"]:
            check(row, project)
        check(bundle["organizations"][0], organization)
        viewer = {"layout", "selfTime", "breakdown", "parentBox"}
        self.assertEqual(set(c.call("GET", "me/preferences")["spanViewer"]), viewer)
        self.assertEqual(set(c.call("PUT", "me/preferences/span-viewer", dict(layout="flame"))), viewer)
        self.assertEqual(set(self.bundle), {"token", "user", "project", "projects", "organizations"})
        check(self.bundle["project"], project)
        check(self.bundle["organizations"][0], organization)
        root = f"organizations/{self.org}/"
        def invite():
            c.call("POST", root+"invitations", dict(email="new@example.com", role="user"), status=201)
            return "invitations/"+self.link("accept-invitation")
        link = invite()
        pending, = c.call("GET", root+"invitations")
        check(pending, ["id", "organizationId", "email", "role", "invitedBy", "inviterName", "status", "expiresAt",
                        "createdAt"])
        self.assertEqual(set(c.call("GET", link)), {"email", "organizationName", "inviterName", "existsAsUser",
                                                     "role"})
        account = c.call("POST", link+"/accept", dict(name="Jo", password="sample-passphrase"), status=201)
        self.assertEqual(set(account), {"token", "user", "projects", "organizations"})
        for row in account["projects"]:
            check(row, project)
        member = root+"members/"+str(account["user"]["id"])
        c.call("DELETE", member)
        link = invite()
        joined = c.call("POST", link+"/accept-existing", token=account["token"])
        self.assertEqual(set(joined), {"message", "projects"})
        for row in joined["projects"]:
            check(row, project)
        c.call("DELETE", member)
        invite()
        mine = c.call("GET", "me/invitations", token=account["token"])
        self.assertEqual(set(mine), {"canCreateOrganization", "invitations"})
        check(mine["invitations"][0], ["id", "organizationId", "organizationName", "inviterName", "role",
                                       "expiresAt", "createdAt"])
        joined = c.call("POST", "me/invitations/"+str(mine["invitations"][0]["id"])+"/accept", token=account["token"])
        self.assertEqual(set(joined), {"organizationId", "organizations", "projects"})
        check(joined["organizations"][0], organization)
        for row in joined["projects"]:
            check(row, project)


if __name__ == "__main__":
    unittest.main()
