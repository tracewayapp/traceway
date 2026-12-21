"""Loopback OIDC issuer for browser redirects, setup and account recovery."""
import base64
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import socket
from threading import Thread
import time
import unittest
from urllib.parse import urlsplit, parse_qs, urlencode
from server import fresh

SECRET = 'local-sso-' * 4


def encode(data):
    return base64.urlsafe_b64encode(data).rstrip(b'=')


class Issuer(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def send(self,data):
        body = json.dumps(data).encode()
        self.send_response(200)
        self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path=='/userinfo':
            self.send(dict(sub='user',email='reader@example.net',email_verified=True,name='Reader'))
        else:
            url = self.server.url
            self.send(dict(issuer=url, authorization_endpoint=url+getattr(self.server,'login','/login'),token_endpoint=url+'/token',
                           userinfo_endpoint=url+'/userinfo'))

    def do_POST(self):
        self.rfile.read(int(self.headers['content-length']))
        claims = dict(iss=self.server.url,sub='user',aud='web',exp=int(time.time())+600,iat=int(time.time()))
        alg = getattr(self.server,'alg','HS256')
        jwt = encode(json.dumps(dict(alg=alg,typ='JWT')).encode())+b'.'+encode(json.dumps(claims).encode())
        sig = encode(hmac.digest(SECRET.encode(),jwt,hashlib.sha256))
        self.send(dict(access_token='local',token_type='Bearer',expires_in=600,
                       id_token=(jwt+b'.'+sig).decode()))


class Sso(unittest.TestCase):
    def start(self,alg='HS256',manual=False):
        issuer = ThreadingHTTPServer(('127.0.0.1',0),Issuer)
        issuer.url = 'http://127.0.0.1:'+str(issuer.server_port)
        self.addCleanup(issuer.server_close)
        self.addCleanup(issuer.shutdown)
        issuer.alg = alg
        Thread(target=issuer.serve_forever,daemon=True).start()
        urls = dict(OIDC_AUTH_URL='/login',OIDC_TOKEN_URL='/token',OIDC_USER_INFO_URL='/userinfo') if manual else \
            dict(OIDC_DISCOVERY_URL='/discovery')
        c = self.enterContext(fresh(OIDC_CLIENT_ID='web',OIDC_CLIENT_SECRET=SECRET,OIDC_DISPLAY_NAME='Example',
                                    **{k:issuer.url+v for k,v in urls.items()}))
        self.assertEqual(c.call('GET','auth/providers'),dict(providers=['oidc'],providerLabels=dict(oidc='Example'),
                                                              passwordLoginEnabled=True))
        c.conn.request('GET','/api/auth/start/oidc')
        r = c.conn.getresponse()
        body = r.read()
        self.assertEqual(r.status,307)
        cookie = r.getheader('Set-Cookie').split(';')[0]
        location = r.getheader('Location')
        state = parse_qs(urlsplit(location).query)['state'][0]
        self.assertEqual(len(state),88)
        self.assertTrue(location.endswith('%3D%3D'))
        self.assertEqual([k.split('=')[0] for k in urlsplit(location).query.split('&')],
                         ['client_id','redirect_uri','response_type','scope','state'])
        self.assertEqual(r.getheader('Content-Type'),'text/html; charset=utf-8')
        self.assertEqual(body,('<a href="'+location.replace('&','&amp;')+'">Temporary Redirect</a>.\n\n').encode())
        path = '/api/auth/callback/oidc?'+urlencode(dict(state=state,code='example'))
        def callback():
            c.conn.request('GET',path,headers={'Cookie':cookie})
            r = c.conn.getresponse()
            self.body = r.read()
            self.assertEqual(r.status,303)
            return urlsplit(r.getheader('Location'))
        result = callback()
        self.assertEqual(result.path,'/auth/callback',result.query)
        self.assertEqual(callback().path,'/login')
        self.assertEqual(self.body,('<a href="http://127.0.0.1:'+str(c.conn.port)+'/login?error=oauth_failed">See Other</a>.\n\n').encode())
        args = parse_qs(result.fragment)
        self.assertEqual(args['needsSetup'],['true'])
        if report := os.getenv("TEST_ROUTE_FILE"):
            with open(report, "a") as out:
                print("GET /auth/start/oidc", file=out)
                print("GET /auth/callback/oidc", file=out)
        if evidence := os.getenv("TEST_EVIDENCE_FILE"):
            with open(evidence, "a") as out:
                print("GET /api/auth/start/:provider",r.status,"sso.py",file=out)
                print("GET /api/auth/callback/:provider 303 sso.py",file=out)
        c.token = args['token'][0]
        return c

    def test_setup(self):
        c = self.start()
        req = dict(organizationName='Lab',timezone='UTC',framework='opentelemetry',projectName='Store')
        data = c.call('POST','auth/finish-setup',req,status=201)
        self.assertEqual(data['project']['name'],'Store')
        self.assertEqual((data['project']['healthcheckPaths'],data['project']['role']),(None,''))
        self.assertEqual(data['projects'][0]['role'],'owner')
        self.assertEqual(data['organizations'][0]['role'],'owner')
        c.call('POST','auth/finish-setup',req,status=409)
        c.call('POST','organizations',dict(name='New'),status=422)

    def test_endpoints_set_by_hand(self):
        """They name no key set, so a provider that signs with RS256 is trusted for its token endpoint."""
        self.start('RS256',manual=True)

    def test_recover(self):
        c = self.start()
        org = c.call('POST','organizations',dict(name=' Lab '),status=201)
        self.assertEqual(org['timezone'],'UTC')
        self.assertEqual(org['role'],'owner')
        self.assertEqual(org['name'],'Lab')
        self.assertEqual(list(org),['id','name','role','timezone'])


    def test_odd_authorization_endpoint(self):
        """A provider's endpoint is redirected to as Go's http.Redirect writes it: line breaks become
        spaces, other bytes below 0x80 are sent as they are and the rest as lowercase escapes."""
        for login, sent in [('/lo\x01gin', b'/lo\x01gin'), ('/lo\r\ngin', b'/lo  gin'), ('/lo\x7f', b'/lo\x7f'),
                            ('/\u00e9', b'/%c3%a9')]:
            issuer = ThreadingHTTPServer(('127.0.0.1',0),Issuer)
            issuer.url = 'http://127.0.0.1:'+str(issuer.server_port)
            issuer.login = login
            self.addCleanup(issuer.server_close)
            self.addCleanup(issuer.shutdown)
            Thread(target=issuer.serve_forever,daemon=True).start()
            with fresh(OIDC_CLIENT_ID='web',OIDC_CLIENT_SECRET=SECRET,OIDC_DISCOVERY_URL=issuer.url+'/discovery') as c:
                with socket.create_connection(('127.0.0.1',c.conn.port)) as s:
                    s.sendall(b'GET /api/auth/start/oidc HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n')
                    data = b''
                    while chunk := s.recv(65536):
                        data += chunk
                head = data.split(b'\r\n\r\n')[0].split(b'\r\n')
                self.assertEqual(head[0], b'HTTP/1.1 307 Temporary Redirect')
                location = [h for h in head if h.lower().startswith(b'location: ')]
                self.assertEqual(len(location), 1, head)
                self.assertTrue(location[0][10:].startswith(issuer.url.encode()+sent+b'?client_id=web&'), location)


if __name__ == '__main__':
    unittest.main()
