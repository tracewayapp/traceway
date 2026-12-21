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
        self.org = self.c.register()["organizations"][0]["id"]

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


if __name__ == "__main__":
    unittest.main()
