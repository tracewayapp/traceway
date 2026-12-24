"""Local protocol receivers. The third-party credentials are deliberately fictitious."""
from email import policy
from email.parser import BytesParser
from http.server import HTTPServer
from queue import Queue
from socketserver import TCPServer, StreamRequestHandler
import json
import os
import subprocess
import tempfile
import threading
import time
import unittest

from server import REGISTRATION, fresh, iso, PAGE
from monitors import Endpoint


class Mail(StreamRequestHandler):
    def handle(self):
        self.wfile.write(b"220 localhost SMTP\r\n")
        while line := self.rfile.readline():
            if not line.strip():
                return
            command = line.split()[0].upper()
            if command == b"QUIT":
                self.wfile.write(b"221 bye\r\n")
                return
            if command == b"DATA":
                self.wfile.write(b"354 end with .\r\n")
                raw = bytearray()
                while (data := self.rfile.readline()) and data != b".\r\n":
                    raw.extend(data)
                self.server.messages.put(BytesParser(policy=policy.default).parsebytes(raw))
            self.wfile.write(b"250 OK\r\n")


class Channels(unittest.TestCase):
    def receiver(self, kind, handler):
        server = self.enterContext(kind(("127.0.0.2" if kind is HTTPServer else "127.0.0.1",0), handler))
        server.messages = Queue()
        threading.Thread(target=server.serve_forever,args=(.01,),daemon=True).start()
        self.addCleanup(server.shutdown)
        return server

    def setUp(self):
        self.mail = self.receiver(TCPServer, Mail)
        self.sink = self.receiver(HTTPServer, Endpoint)
        self.url = f"http://127.0.0.2:{self.sink.server_port}/"
        self.c = self.enterContext(fresh(SMTP_ENABLED="true", SMTP_HOST="127.0.0.1",
            SMTP_PORT=str(self.mail.server_address[1]),SMTP_FROM="test@example.com"))
        self.org=self.c.register()["organizations"][0]["id"]

    def create(self, kind, config, status=201):
        return self.c.call("POST", "notification-channels", dict(name=kind, channelType=kind, config=config),
                           scoped=True,status=status)

    def test_validation(self):
        for kind, config, reason in [
            ("slack", {}, "Slack webhook URL is required"),
            ("telegram",dict(botToken="bad"),"Telegram bot token format looks invalid"),
            ("telegram",dict(botToken="1:secret"),"Telegram chat ID is required"),
            ("github",dict(token="fake",owner="lab"),"GitHub repo is required"),
            ("pushover",dict(appToken="fake",userKey="lab",priority=2,retry=29),"Pushover retry"),
            ("email",dict(recipients=["bad"]),"invalid email address"),
            ("email",dict(recipients=["a@example.com"]*11),"maximum 10 recipients allowed")]:
            with self.subTest(kind=kind):
                self.assertIn(reason,self.create(kind, config,422)["error"])
        for kind,config in [
            ("telegram",dict(botToken="1:secret",chatId="42")),
            ("github",dict(token="fake",owner="lab",repo="repo")),
            ("pushover",dict(appToken="fake",userKey="lab",priority=2,retry=30,expire=60))]:
            self.assertEqual(self.create(kind,config)["config"],config)

    def raw(self, path, kind, config, status):
        body = ('{"name":"n","%s":"%s","config":%s}' % ("channelType" if path.startswith("notification") else "methodType", kind, config)).encode()
        return self.c.call("POST", path, body, scoped=True, status=status)

    def test_config_decoding(self):
        for kind, config in [
            ("slack", '{"channel":[1]}'),
            ("slack", '{"webhookUrl":5}'),
            ("pushover", '{"ttl":"x"}'),
            ("pushover", '{"priority":99999999999999999999}'),
            ("telegram", '{"chatId":7,"botToken":"1:secret"}'),
            ("github", '{"token":"t","owner":"o","repo":"r","labels":[1]}'),
            ("webhook", '{"url":"https://example.com/x","headers":{"a":1}}'),
            ("webhook", '["https://example.com/x"]'),
            ("email", '{"recipients":["a@example.com",5]}')]:
            for path in ("notification-channels", "contact-methods"):
                if path == "contact-methods" and kind not in ("slack", "pushover", "telegram"):
                    continue
                with self.subTest(kind=kind, config=config, path=path):
                    self.assertTrue(self.raw(path, kind, config, 422)["error"].startswith(f"invalid {kind} config: "))
        nulls = '{"webhookUrl":"%s","username":"Alarm","channel":null}' % self.url
        slack = self.raw("notification-channels", "slack", nulls, 201)
        mail = self.raw("notification-channels", "email", '{"recipients":["sink@example.com"]}', 201)
        for channel in (slack, mail):
            self.c.call("POST", f'notification-channels/{channel["id"]}/test', {}, scoped=True)
        self.assertEqual(self.sink.messages.get(timeout=8)[0]["username"], "Alarm")
        self.assertEqual(str(self.mail.messages.get(timeout=8)["To"]), "sink@example.com")

    def test_ack_link(self):
        import re
        import paging
        create=lambda path,body:self.c.call("POST",path,body,status=201,scoped=True)
        for addr in ["first@example.com","later@example.com"]:
            create("contact-methods",dict(methodType="email",config=dict(email=addr)))
        self.c.call("PUT","user-notification-rules",dict(high=[
            dict(contactMethodId=1,delayMinutes=0),dict(contactMethodId=2,delayMinutes=10)],low=[]),scoped=True)
        paging.setup(self.c,self.org)
        mail=self.mail.messages.get(timeout=8)
        self.assertEqual(str(mail["To"]),"first@example.com")
        link=re.search(r"ack/twk_[A-Za-z0-9_-]+",mail.get_body(("plain",)).get_content()).group()
        for _ in range(2):
            self.assertEqual(self.c.call("GET",link,token="")["status"],"open")
        self.assertEqual(set(self.c.call("GET",link,token="")),{"subject","body","severity","urgency","status","ruleName",
            "projectName","eventCount","lastEventAt","createdAt","acknowledgedAt","acknowledgedByName"})
        self.assertEqual(self.c.call("POST",link,{},token=""),dict(acknowledgedBy=1,status="acknowledged"))
        self.assertEqual(list(self.c.call("POST",link,{},token="")),["status"])
        detail=self.c.call("GET","pages/1",scoped=True)
        self.assertEqual(detail["page"]["acknowledgedVia"],"link")
        self.assertIn("cancelled",[n["status"] for n in detail["notifications"]])
        self.c.call("POST","pages/1/resolve",{},scoped=True)
        self.c.call("GET",link,token="",status=404)

    def test_delivery(self):
        mail = self.create("email",dict(recipients=["sink@example.com"]))
        slack = self.create("slack",dict(webhookUrl=self.url,username="Alarm",channel="#alerts"))
        for channel in (slack,mail):
            self.c.call("POST",f'notification-channels/{channel["id"]}/test',{},scoped=True)
            self.c.call("POST","notification-rules",dict(name=channel["name"],channelId=channel["id"],
                        ruleType="new_error",config={}),scoped=True,status=201)
        row = dict(recordedAt=iso(time.time()),stackTrace="CartError: failure")
        self.c.call("POST","report",dict(collectionFrames=[dict(stackTraces=[row])]),token=self.c.ingest)
        for title, color in [("Traceway Test Notification","#2196F3"),("[Orders] New error: CartError","#F44336")]:
            msg,_ = self.sink.messages.get(timeout=8)
            self.assertEqual((msg["username"],msg["channel"]),("Alarm","#alerts"))
            item, = msg["attachments"]
            self.assertEqual((item["color"],item["footer"],item["title"]),(color,"Traceway Alerts",title))
            if color == "#F44336":
                self.assertIn("/issues/",item["title_link"])
            email = self.mail.messages.get(timeout=8)
            self.assertEqual(str(email["To"]),"sink@example.com")
            self.assertEqual(str(email["Subject"]),("[INFO] " if color=="#2196F3" else "[CRITICAL] ")+title)
            self.assertEqual([p.get_content_type() for p in email.iter_parts()],["text/plain","text/html"])
            self.assertIn(item["text"],email.get_body(("plain",)).get_content().replace("\r\n","\n"))
        for _ in range(100):
            rows=self.c.call("POST","notification-history",PAGE,scoped=True)["data"]
            if len(rows)>=2:
                break
            time.sleep(.025)
        self.assertCountEqual([(r["channelType"],r["status"]) for r in rows],[("email","sent"),("slack","sent")])
        self.assertEqual(list(rows[0]),["ruleId","ruleType","ruleName","channelType","channelName","severity","subject",
            "body","status","errorMessage","url","createdAt"])
        rule_keys=["id","projectId","channelId","name","ruleType","config","enabled","cooldownMinutes","severity",
            "snoozedUntil","createdBy","createdAt","updatedAt"]
        for path,body in (("snooze",dict(minutes=5)),("toggle",{})):
            self.assertEqual(list(self.c.call("POST","notification-rules/1/"+path,body,scoped=True)),rule_keys)
        self.assertEqual(list(mail),["id","projectId","name","channelType","config","enabled","createdBy","createdAt","updatedAt"])


if __name__=="__main__":
    unittest.main()
