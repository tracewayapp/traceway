"""Private certificate authority and loopback targets for synthetic monitoring."""
from http.server import HTTPServer
from pathlib import Path
from socketserver import TCPServer, StreamRequestHandler
import ssl
import subprocess
import tempfile
import threading
import time
import unittest

from server import fresh, PAGE
from monitors import Endpoint


class Echo(StreamRequestHandler):
    def handle(self):
        if self.rfile.readline() == b"PING\n":
            self.wfile.write(b"PO")
            time.sleep(.025)
            self.wfile.write(b"NG\n")


class Health(Endpoint):
    def do_GET(self):
        super().do_GET()
        self.wfile.write(b'{"status":"ok"}')


class Probes(unittest.TestCase):
    def start(self):
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory()))
        key, cert = self.dir/"key", self.dir/"cert"
        subprocess.run(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-days","10",
                        "-subj","/CN=localhost","-addext","subjectAltName=IP:127.0.0.1",
                        "-keyout",key,"-out",cert],stderr=subprocess.DEVNULL,check=True)
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.load_cert_chain(cert,key)
        self.c = self.enterContext(fresh(SSL_CERT_FILE=str(cert)))
        self.c.register()

    def target(self, server, handler, tls):
        target = self.enterContext(server(("127.0.0.1",0), handler))
        target.code = 200
        if tls:
            target.socket = self.tls.wrap_socket(target.socket, server_side=True)
        threading.Thread(target=target.serve_forever,args=(.01,),daemon=True).start()
        self.addCleanup(target.shutdown)
        return target.server_address[1]

    def run_probe(self, kind, cfg):
        base="synthetics/checks"
        body=dict(name="Probe",checkType=kind,intervalSeconds=3600,timeoutSeconds=3,
                  failureThreshold=1,config=cfg)
        check=self.c.call("POST",base,body,scoped=True,status=201)
        path=f'{base}/{check["id"]}'
        self.c.call("POST",path+"/run",{},scoped=True)
        for _ in range(250):
            rows=self.c.call("POST",path+"/results",PAGE,scoped=True)["data"]
            if rows:
                return rows[0]
            time.sleep(.02)
        self.fail("no result")

    def test_restricted(self):
        self.c=self.enterContext(fresh(SYNTHETICS_ALLOW_PRIVATE_TARGETS="false"))
        body=dict(name="Probe",checkType="http",intervalSeconds=3600,timeoutSeconds=3,
                  failureThreshold=1)
        self.c.register()
        for host in ("127.0.0.1","localhost","[::1]","[::ffff:127.0.0.1]","100.64.0.1","169.254.1.1","192.168.0.1"):
            with self.subTest(host=host):
                result=self.c.call("POST","synthetics/checks",dict(body,config=dict(url=f"http://{host}/")),
                                   scoped=True,status=422)
                self.assertEqual(result["error"],"The URL must point at a public address.")
        self.c.call("POST","synthetics/checks",dict(body,enabled=False,config=dict(url="https://192.0.2.1/")),
                    scoped=True,status=201)
        cfg=dict(host="127.0.0.1",port=self.target(TCPServer,Echo,False))
        result=self.run_probe("tcp",cfg)
        self.assertEqual(result["status"],"down")
        self.assertIn("private address",result["errorMessage"])

    def test_https(self):
        self.start()
        port=self.target(HTTPServer,Endpoint,True)
        result=self.run_probe("http",dict(url=f"https://127.0.0.1:{port}/",skipTlsVerify=True,
            assertions=dict(tlsMinDaysRemaining=11)))
        self.assertEqual(result["status"],"down")
        self.assertEqual(result["tlsDaysRemaining"],9)
        self.assertEqual(result["errorMessage"],"TLS certificate expires in 9 days (minimum 11)")

        url=f"http://127.0.0.1:{self.target(HTTPServer,Health,False)}/"
        for pattern,status in [('{"status":"ok"}',"up"),('{"status":"[a[b]"',"down")]:
            with self.subTest(pattern=pattern):
                result=self.run_probe("http",dict(url=url,assertions=dict(bodyRegex=pattern)))
                self.assertEqual(result["status"],status,result)

    def test_tcp(self):
        self.start()
        for tls in [False,True]:
            with self.subTest(tls=tls):
                cfg=dict(host="127.0.0.1",port=self.target(TCPServer,Echo,tls),useTls=tls,
                         sendPayload="PING\n",expectContains="PONG",tlsMinDaysRemaining=5)
                result=self.run_probe("tcp",cfg)
                self.assertEqual(result["tlsDaysRemaining"],9 if tls else -1,result)
                self.assertEqual(result["status"],"up" if tls else "down")
                if not tls:
                    self.assertIn("does not use TLS",result["errorMessage"])


if __name__=="__main__":
    unittest.main()
