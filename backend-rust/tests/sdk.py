from contextlib import closing
import gzip
import hashlib
import json
import sqlite3
import unittest
from uuid import uuid4
from server import fresh


def field(number, data):
    return bytes([8*number+2,len(data)])+data


def rule(mode):
    return dict(name="Console",settings=dict(signals=dict(console=dict(mode=mode))))


class Sdk(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())
        self.c.register(framework="react")

    def f(self,method,path,body=None,status=200):
        return self.c.call(method,"sdk-config/"+path,body,status=status,scoped=True)

    def test_rules(self):
        f=self.f
        only=dict(all=[dict(key="version",op="version",value=">=2.4 <3"),
                       dict(key="name",op="glob",value="P*?e"),
                       dict(key="cost",op="gte",value="100")])
        a=f("POST","rules",rule("stream"),201)
        b=f("POST","rules",dict(rule("buffer"),conditions=only),201)
        self.assertEqual(b["conditions"]["all"][2]["value"],100)
        def preview(**extra):
            return f("POST","preview",dict(attributes=dict(version="2.5.0",cost="101",name="probe")|extra))
        self.assertEqual(preview()["settings"]["signals"]["console"]["mode"],"buffer")
        self.assertEqual(preview(version="3.0")["configHash"],"cb092b3d7ca94214802ab9dfa636d4a48510fe3c593f640160c34fc1d7a5b3d2")
        f("PUT","rules/reorder",dict(ids=[a["id"],a["id"]]),422)
        f("PUT","rules/reorder",dict(ids=[b["id"],a["id"]]))
        self.assertEqual([x["id"] for x in preview()["matchedRules"]],[b["id"],a["id"]])
        old=f("GET","rules")["data"][0]
        path="rules/"+str(b["id"])
        edit=dict(rule("off"),expectedUpdatedAt=old["updatedAt"])
        f("PUT",path,edit)
        f("PUT",path,edit,409)
        f("DELETE",path)
        for settings in [dict(enabled=True,unknown=True),dict(metrics=dict(sampleRate=.0001)),
                         dict(limits={}),dict(captures=[{}]),dict(signals=dict(console=dict(mode="unknown")))]:
            f("POST","rules",dict(name="Invalid",settings=settings),422)
        self.assertEqual(len(f("GET","rules")["data"]),1)

    def test_key_order(self):
        f=self.f
        f("POST","rules",dict(name="Both",settings=dict(signals=dict(console=dict(mode="stream"),network=dict(mode="off")))),201)
        cap=f("POST","captures",dict(target=dict(kind="user",value="test"),durationMinutes=10),201)
        capture_keys=["deliveredAt","appliedAt","receivedAt","id","projectId","label","conditions","actions","expiresAt",
            "cancelledAt","createdBy","createdAt","active","status"]
        self.assertEqual(list(cap),capture_keys)
        self.assertEqual(list(f("GET","captures")["data"][0]),capture_keys)
        result=f("POST","preview",dict(attributes={"user.id":"test"}))
        self.assertEqual(list(result),["configHash","heartbeatIntervalSeconds","matchedCaptures","matchedRules","settings"])
        self.assertEqual(list(result["settings"]),["schemaVersion","signals","captures"])
        self.assertEqual(list(result["settings"]["signals"]),["network","console"])
        self.assertEqual(list(result["settings"]["captures"][0]),["id","until","lookbackSeconds","signals","replay"])
        trigger=dict(id="t",steps=[dict(match=dict(key="signal",op="eq",value="console"))],actions=[dict(type="emit",eventName="e",attributes=dict(z="1",a="2",m="3"))])
        stored=f("POST","rules",dict(name="Emit",settings=dict(triggers=[trigger])),201)
        self.assertEqual(list(stored["settings"]["triggers"][0]["actions"][0]["attributes"]),["a","m","z"])
        self.assertEqual(f("POST","preview",dict(attributes={}))["configHash"],"ef629e56b2eea491b2fd192aed7d23532225eccda4c7f06bf95018e9319d3101")

    def test_documents(self):
        def answer(**doc):
            return self.c.call("POST","sdk-config/rules",dict(name="Doc",**doc),status=422,scoped=True)["error"]
        def refused(message,**doc):
            self.assertEqual(answer(**doc),message)
        for doc,named in [(dict(zzz=1),"zzz"),(dict(enabled="x"),"boolean"),(dict(triggers=["x"]),"x"),
                          (dict(buffer=dict(maxBytes=1.5)),"1.5"),("x","x"),(dict(signals=dict(zzz={})),"zzz")]:
            error=answer(settings=doc)
            self.assertTrue(error.startswith("settings are not a valid document: ") and named in error,error)
        error=answer(conditions=dict(rollout=dict(percent="5")))
        self.assertTrue(error.startswith("conditions are not a valid document: "),error)
        refused("captures are created from the dashboard and cannot be part of a rule",settings=dict(captures=[{}]))
        refused("limits come from the organization's plan and cannot be part of a rule",settings=dict(limits={}))
        refused("signals.console.mode must be off, buffer or stream",settings=dict(signals=dict(console=dict(mode="x"))))
        refused("metrics.sampleRate must be 0 or between 0.001 and 1",settings=dict(metrics=dict(sampleRate=.0001)))
        refused("triggers[1]: duplicate id \"a\"",settings=dict(triggers=[dict(id="a"),dict(id="a")]))
        refused("triggers[0]: steps[0].match: all and any need at least one matcher",settings=dict(triggers=[dict(
            id="a",steps=[dict(match=dict(all=[]))],actions=[dict(type="emit",eventName="e")])]))
        refused('conditions[0]: op "bad" is not one of eq, neq, in, not_in, contains, icontains, starts_with, glob, exists, not_exists, gt, gte, lt, lte, version',
                conditions=dict(all=[dict(key="a",op="bad",value="x")]))
        refused("conditions[0]: gt needs a number",conditions=dict(all=[dict(key="a",op="gt",value="0x10")]))
        made=self.c.call("POST","sdk-config/rules",dict(name="Doc",
            settings=dict(signals=dict(console=dict(mode="off",sampleRate=1.0),errors=dict(mode="off")),triggers=[],sessions=None),
            conditions=dict(all=[dict(key="a",op="gt",value=" 1000 ")])),status=201,scoped=True)
        self.assertEqual(made["settings"],dict(schemaVersion=1,signals=dict(errors=dict(mode="off"),console=dict(mode="off",sampleRate=1))))
        self.assertEqual(list(made["settings"]["signals"]),["errors","console"])
        self.assertEqual(made["conditions"],dict(all=[dict(key="a",op="gt",value=1000)]))
        self.assertNotIn("triggers",self.c.call("POST","sdk-config/preview",dict(attributes={}),scoped=True)["settings"])

    def test_wire(self):
        f=self.f
        uid=uuid4()
        bare=field(1,uid.bytes)
        user=field(1,b"user.id")+field(2,field(1,b"test"))
        poll=bare+field(3,field(1,user))+b"\x20\x02"
        def send(raw,status=200,**headers):
            return self.c.call("POST","otel/v1/opamp",raw,headers={"Content-Type":"application/x-protobuf",**headers},
                               token=self.c.ingest,status=status)
        send(poll,415,**{"Content-Type":"application/json"})
        send(b"bad",400)
        send(poll,400,**{"OpAMP-Instance-UID":str(uuid4())})
        send(gzip.compress(b"x"*65537),413,**{"Content-Encoding":"gzip"})
        self.assertIn(b"\x30\x01",send(bare))
        f("POST","rules",rule("stream"),201)
        preview=f("POST","preview",dict(attributes={"user.id":"test"}))
        raw=send(gzip.compress(poll),**{"Content-Encoding":"gzip"})
        expected=json.dumps(preview["settings"],separators=(",",":")).encode()
        digest=hashlib.sha256(expected).digest()
        for token in [uid.bytes,expected,b"application/json",digest,hashlib.sha256(b"300").digest()]:
            self.assertIn(token,raw)
        self.assertNotIn(expected,send(poll+field(7,field(1,digest))))
        cap=f("POST","captures",dict(target=dict(kind="user",value="test"),durationMinutes=10),201)
        current=f("POST","preview",dict(attributes={"user.id":"test"}))
        self.assertEqual(current["matchedCaptures"],[cap["id"]])
        self.assertEqual(current["heartbeatIntervalSeconds"],60)
        self.assertIn(cap["id"].encode(),send(poll))
        f("DELETE","captures/"+cap["id"])
        self.assertEqual(f("GET","captures")["data"][0]["status"],"Cancelled")
        self.assertNotIn(cap["id"].encode(),send(poll))

    def test_rules_that_cannot_be_read(self):
        """A client is told when to ask again, in the header and in the message."""
        def move(old,new):
            with closing(sqlite3.connect(self.c.directory/"traceway.db")) as db,db:
                db.execute(f"ALTER TABLE {old} RENAME TO {new}")
        poll=field(1,uuid4().bytes)+field(3,field(1,field(1,b"user.id")+field(2,field(1,b"test"))))
        def send(status):
            return self.c.call("POST","otel/v1/opamp",poll,headers={"Content-Type":"application/x-protobuf"},
                               token=self.c.ingest,status=status)
        move("sdk_config_rules","away")
        raw=send(503)
        self.assertIn(b"remote config is temporarily unavailable",raw)
        self.assertEqual((self.c.last_headers["Retry-After"],self.c.last_headers["Content-Type"]),
                         ("60","application/x-protobuf"))
        move("away","sdk_config_rules")
        send(200)


if __name__=="__main__":
    unittest.main()
