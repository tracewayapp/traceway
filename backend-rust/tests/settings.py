"""The settings of one installation, as an operator writes them for the Go server."""
import json
import os
from pathlib import Path
import secrets
import ssl
import subprocess
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.request import Request, urlopen
import unittest

import channels
from objects import Objects
from server import REGISTRATION, fresh, serve

STORES = json.loads(os.getenv("TEST_DATABASES", "{}"))


class SecureMail(channels.StreamRequestHandler):
    """A relay with STARTTLS and a password, or one that offers neither TLS nor a reason to need it."""
    def handle(self):
        self.wfile.write(b"220 relay ESMTP\r\n")
        while line := self.rfile.readline():
            if not line.strip():
                return
            command = line.split()[0].upper()
            if command == b"EHLO":
                offer = b"250-STARTTLS\r\n" if self.server.tls and not isinstance(self.connection, ssl.SSLSocket) else b""
                self.wfile.write(b"250-relay\r\n" + offer + b"250 AUTH PLAIN\r\n")
            elif command == b"STARTTLS":
                self.wfile.write(b"220 go\r\n")
                self.connection = self.server.tls.wrap_socket(self.connection, server_side=True)
                self.rfile, self.wfile = self.connection.makefile("rb"), self.connection.makefile("wb", 0)
            elif command == b"AUTH":
                self.wfile.write(b"235 welcome\r\n")
            elif command == b"DATA":
                self.wfile.write(b"354 end with .\r\n")
                while (data := self.rfile.readline()) and data != b".\r\n":
                    pass
                self.server.messages.put(isinstance(self.connection, ssl.SSLSocket))
                self.wfile.write(b"250 OK\r\n")
            elif command == b"QUIT":
                self.wfile.write(b"221 bye\r\n")
                return
            else:
                self.wfile.write(b"250 OK\r\n")


class Settings(unittest.TestCase):
    receiver = channels.Channels.receiver

    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory()))

    def server(self, **settings):
        return self.enterContext(serve(os.environ["SERVER"], self.home, secrets.token_hex(32), settings=settings))

    def certificate(self):
        def openssl(*args):
            subprocess.run(["openssl", *args], check=True, cwd=self.home, stderr=subprocess.DEVNULL)
        openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "ca.key", "-out", "ca.crt", "-days", "2", "-subj", "/CN=Private CA")
        openssl("req", "-newkey", "rsa:2048", "-nodes", "-keyout", "key.pem", "-out", "csr", "-subj", "/CN=relay")
        (self.home/"san").write_text("subjectAltName=DNS:localhost,IP:127.0.0.1")
        openssl("x509", "-req", "-in", "csr", "-CA", "ca.crt", "-CAkey", "ca.key", "-CAcreateserial", "-days", "2", "-out", "cert.pem", "-extfile", "san")
        return dict(SSL_CERT_FILE=str(self.home/"ca.crt"), SSL_CERT_DIR=str(self.home))

    def test_env_file(self):
        """Values that other .env parsers cut, reject or read from the first of two lines."""
        stores = "".join(f"{k}='{v}'\n" for k, v in STORES.items())
        (self.home/".env").write_text(f"""# Server
OIDC_DISPLAY_NAME=Company SSO
HEALTH_DEEP_TOKEN=old
DISABLE_PASSWORD_LOGIN: false
{stores}HEALTH_DEEP_TOKEN=pa$$word # rotated
DISABLE_PASSWORD_LOGIN='true'
PORTS=1
""")
        c = self.server(**dict.fromkeys(STORES))
        answer = c.call("GET", "auth/providers")
        self.assertEqual(answer["providerLabels"]["oidc"], "Company SSO")
        self.assertFalse(answer["passwordLoginEnabled"])
        c.call("GET", "health/deep", token="old", status=401)
        c.call("GET", "health/deep", token="pa$$word")

    def reset_mail(self, tls, **settings):
        relay = self.receiver(channels.TCPServer, SecureMail)
        relay.tls = tls
        c = self.server(SMTP_ENABLED="true", SMTP_HOST="127.0.0.1", SMTP_PORT=str(relay.server_address[1]), SMTP_USERNAME="mailer",
                        SMTP_PASSWORD="secret", SMTP_FROM="Traceway Alerts <alerts@example.com>", **settings)
        c.register()
        c.call("POST", "forgot-password", dict(email=REGISTRATION["email"]))
        self.assertEqual(relay.messages.get(timeout=5), bool(tls))

    def test_mail_private_authority(self):
        """A relay whose certificate only the system's bundle vouches for."""
        trust = self.certificate()
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(self.home/"cert.pem", self.home/"key.pem")
        self.reset_mail(context, **trust)

    def test_mail_on_this_machine(self):
        """A password goes to a loopback relay without TLS."""
        self.reset_mail(None)

    def test_slow_store(self):
        """An object that takes longer than half a minute to move is not an error."""
        class Slow(Objects):
            def do_PUT(self):
                time.sleep(33)
                super().do_PUT()
        store = self.enterContext(ThreadingHTTPServer(("127.0.0.2", 0), Slow))
        store.objects, store.requests, store.invalid = {}, [], False
        threading.Thread(target=store.serve_forever, args=(.01,), daemon=True).start()
        self.addCleanup(store.shutdown)
        c = self.server(STORAGE_TYPE="s3", S3_BUCKET="artifacts", S3_REGION="us-east-1", S3_ACCESS_KEY="local-fixture",
                        S3_SECRET_KEY="synthetic-secret", S3_ENDPOINT=f"http://127.0.0.2:{store.server_port}")
        org = c.register()["organizations"][0]["id"]
        check = c.call("POST", "synthetics/checks", dict(name="Shop", checkType="http", config=dict(url="http://127.0.0.2:1/"), intervalSeconds=3600, timeoutSeconds=5, failureThreshold=1),
                       scoped=True, status=201)
        page = c.call("POST", f"organizations/{org}/status-pages", dict(name="Shop", slug="shop-status", checkIds=[check["id"]], isPublic=True), status=201)
        c.conn.timeout = 60
        c.conn.close()
        c.call("POST", f"organizations/{org}/status-pages/{page['id']}/logo", b"\x89PNG\r\n\x1a\n" + bytes(64), headers={"Content-Type": "image/png"})
        self.assertEqual([method for method, _ in store.requests], ["PUT"])

    @unittest.skipUnless(STORES, "PostgreSQL and ClickHouse only")
    def test_store_authorities(self):
        """sslmode=verify-full accepts what the system trusts and nothing else."""
        trust = self.certificate()
        env = dict(os.environ, PGPASSWORD=STORES["POSTGRES_PASSWORD"])
        def sql(command):
            return subprocess.run(["psql", "-qAtX", "-v", "ON_ERROR_STOP=1", "-h", STORES["POSTGRES_HOST"], "-p", STORES["POSTGRES_PORT"],
                                   "-U", STORES["POSTGRES_USERNAME"], "-d", "postgres", "-c", command],
                                  env=env, check=True, text=True, capture_output=True).stdout.strip()
        self.addCleanup(sql, "ALTER SYSTEM SET ssl = off")
        sql(f"ALTER SYSTEM SET ssl_cert_file = '{self.home}/cert.pem'")
        sql(f"ALTER SYSTEM SET ssl_key_file = '{self.home}/key.pem'")
        sql("ALTER SYSTEM SET ssl = on")
        sql("SELECT pg_reload_conf()")
        time.sleep(1)
        for mode in "verify-full", "verify-ca":
            with serve(os.environ["SERVER"], self.home, secrets.token_hex(32),
                       settings=dict(trust, HOME=str(self.home), POSTGRES_SSLMODE=mode)):
                secure = sql("SELECT bool_and(ssl) FROM pg_stat_ssl JOIN pg_stat_activity USING (pid)"
                             " WHERE backend_type = 'client backend' AND pid <> pg_backend_pid()")
                self.assertEqual(secure, "t")
        with self.assertRaises(RuntimeError):
            with serve(os.environ["SERVER"], self.home, secrets.token_hex(32),
                       settings=dict(SSL_CERT_FILE="/dev/null", SSL_CERT_DIR="/nonexistent", HOME=str(self.home), POSTGRES_SSLMODE="verify-full")):
                self.fail("trusted an unknown authority")

    def test_misspelled_browser_mode(self):
        """Only the exact names count: another spelling is off, not a mode without its secret."""
        with fresh(SYNTHETICS_BROWSER_MODE="Remote", HEALTH_DEEP_TOKEN="deep") as c:
            self.assertEqual(c.call("GET", "health/deep", token="deep")["synthetics"]["browserMode"], "off")

    @unittest.skipUnless(STORES, "PostgreSQL and ClickHouse only")
    def test_unnamed_database(self):
        """Without CLICKHOUSE_DATABASE the tables are in the user's default database."""
        self.server(CLICKHOUSE_DATABASE=None)
        request = Request(STORES["CLICKHOUSE_HTTP_URL"], b"SELECT count() FROM system.tables WHERE database='default' AND name='log_records'",
                          {"X-ClickHouse-User": STORES["CLICKHOUSE_USERNAME"], "X-ClickHouse-Key": STORES["CLICKHOUSE_PASSWORD"]})
        self.assertEqual(urlopen(request).read(), b"1\n")


if __name__ == "__main__":
    unittest.main()
