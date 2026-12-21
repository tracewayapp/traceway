"""Pushover deliveries against a local stand-in for api.pushover.net, reached through HTTPS_PROXY."""
from contextlib import closing
from pathlib import Path
from urllib.parse import parse_qs
import socket
import sqlite3
import ssl
import subprocess
import tempfile
import threading
import time
import unittest

from server import fresh, iso, PAGE


class Pushover(unittest.TestCase):
    def setUp(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        root, key, cert = folder/"root", folder/"key", folder/"cert"
        run = lambda *args: subprocess.run(["openssl",*args],stderr=subprocess.DEVNULL,check=True)
        run("req","-x509","-newkey","rsa:2048","-nodes","-days","10","-subj","/CN=Lab","-keyout",folder/"rootkey","-out",root)
        run("req","-newkey","rsa:2048","-nodes","-subj","/CN=api.pushover.net","-keyout",key,"-out",folder/"csr")
        (folder/"ext").write_text("subjectAltName=DNS:api.pushover.net\nbasicConstraints=CA:FALSE\n")
        run("x509","-req","-in",folder/"csr","-CA",root,"-CAkey",folder/"rootkey","-CAcreateserial","-days","10",
            "-extfile",folder/"ext","-out",cert)
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.load_cert_chain(cert,key)
        self.answer, self.seen = (200,'{"status":1,"request":"r"}'), []
        self.proxy = self.enterContext(socket.create_server(("127.0.0.1",0)))
        threading.Thread(target=self.serve,daemon=True).start()
        self.c = self.enterContext(fresh(SSL_CERT_FILE=str(root),
            HTTPS_PROXY=f"http://127.0.0.1:{self.proxy.getsockname()[1]}"))
        self.c.register()
        self.channel = self.c.call("POST","notification-channels",dict(name="Phone",channelType="pushover",
            config=dict(appToken="app",userKey="user")),scoped=True,status=201)["id"]

    def head(self, stream):
        data = b""
        while b"\r\n\r\n" not in data:
            data += stream.recv(4096)
        return data.split(b"\r\n\r\n",1)

    def serve(self):
        while True:
            try:
                raw,_ = self.proxy.accept()
            except OSError:
                return
            with raw:
                try:
                    target = self.head(raw)[0].split()[1].decode()
                    raw.sendall(b"HTTP/1.1 200 OK\r\n\r\n")
                    with self.tls.wrap_socket(raw,server_side=True) as stream:
                        head,body = self.head(stream)
                        lines = head.decode().split("\r\n")
                        fields = {k.lower():v for k,v in (line.split(": ",1) for line in lines[1:])}
                        while len(body) < int(fields["content-length"]):
                            body += stream.recv(4096)
                        code,text = self.answer
                        self.seen.append((target,lines[0],fields,{k:v[0] for k,v in parse_qs(body.decode()).items()}))
                        stream.sendall(f"HTTP/1.1 {code} X\r\nContent-Type: application/json\r\n"
                            f"Content-Length: {len(text.encode())}\r\nConnection: close\r\n\r\n{text}".encode())
                except (OSError,ValueError,IndexError):
                    pass

    def test_channel_test(self):
        path = f"notification-channels/{self.channel}/test"
        self.assertEqual(self.c.call("POST",path,{},scoped=True),dict(success=True))
        target,line,fields,form = self.seen[0]
        self.assertEqual((target,line),("api.pushover.net:443","POST /1/messages.json HTTP/1.1"))
        self.assertEqual((fields["user-agent"],fields["content-type"]),
                         ("Traceway/1.0","application/x-www-form-urlencoded"))
        self.assertEqual((form["token"],form["user"],form["title"],form["priority"]),
                         ("app","user","Traceway Test Notification","0"))
        for code,text,reason in [
            (200,'{"status":0,"request":"r"}','Pushover returned unexpected response: {"status":0,"request":"r"}'),
            (200,'{"status":1,"request":7}','Pushover returned unexpected response: {"status":1,"request":7}'),
            (400,'{"status":0,"errors":["application token is invalid","user key is invalid"]}',
             "Pushover returned 400: application token is invalid; user key is invalid"),
            (400,"<html>bad request</html>","Pushover returned status 400"),
            (400,'{"errors":[]}',"Pushover returned status 400"),
            (400,'{"errors":["a",1]}',"Pushover returned status 400"),
            (401,'{"errors":["no"]}',"Pushover returned 401: no"),
            (429,'{"status":0,"errors":["try later"]}',"Pushover rate limit exceeded (monthly quota exhausted)"),
            (500,'{"status":0,"errors":["try later"]}',"Pushover returned 500: try later"),
            (502,"","Pushover returned status 502")]:
            with self.subTest(code=code,text=text):
                self.answer = code,text
                self.assertEqual(self.c.call("POST",path,{},scoped=True,status=422),
                                 dict(error="Test notification failed: "+reason))

    def test_retries(self):
        self.c.call("POST","notification-rules",dict(name="Errors",channelId=self.channel,ruleType="new_error",
                    config={}),scoped=True,status=201)
        expected = []
        for i,(code,status,reason) in enumerate([
            (500,"pending","Pushover returned 500: token is invalid"),
            (429,"pending","Pushover rate limit exceeded (monthly quota exhausted)"),
            (400,"failed","Pushover returned 400: token is invalid")]):
            self.answer = code,'{"status":0,"errors":["token is invalid"]}'
            row = dict(recordedAt=iso(time.time()),stackTrace=f"Error{'abc'[i]}: failure")
            self.c.call("POST","report",dict(collectionFrames=[dict(stackTraces=[row])]),token=self.c.ingest)
            expected.append((status,1,reason))
            for _ in range(100):
                with closing(sqlite3.connect(self.c.directory/"traceway.db")) as db:
                    rows = db.execute("select status,attempts,last_error from notification_outbox order by id").fetchall()
                if rows == expected:
                    break
                time.sleep(.1)
            self.assertEqual(rows,expected)
        time.sleep(.5)
        self.assertEqual(len(self.seen),3)
        history = self.c.call("POST","notification-history",dict(PAGE),scoped=True)["data"]
        self.assertEqual([(h["status"],h["channelType"],h["errorMessage"]) for h in history],
                         [("failed","pushover","Pushover returned 400: token is invalid")])


if __name__ == "__main__":
    unittest.main()
