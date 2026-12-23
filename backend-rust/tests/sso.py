"""Loopback OIDC issuer for browser redirects, setup and account recovery. With PEER set to a Go server,
Mixed starts a sign-in on one of the two and finishes it on the other."""
import base64
import hashlib
import hmac
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
from threading import Thread
import time
import unittest
from urllib.parse import urlsplit, parse_qs, urlencode
from server import CLICKHOUSE, fresh, serve

SECRET = 'local-sso-' * 4


def encode(data):
    return base64.urlsafe_b64encode(data).rstrip(b'=')


class Issuer(BaseHTTPRequestHandler):
    @property
    def user(self):
        return getattr(self.server,'user','reader')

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
            self.send(dict(sub=self.user,email=self.user+'@example.net',email_verified=True,name=self.user))
        else:
            url = self.server.url
            self.send(dict(issuer=url, authorization_endpoint=url+getattr(self.server,'login','/login'),token_endpoint=url+'/token',
                           userinfo_endpoint=url+'/userinfo'))

    def do_POST(self):
        self.rfile.read(int(self.headers['content-length']))
        claims = dict(iss=self.server.url,sub=self.user,aud='web',exp=int(time.time())+600,iat=int(time.time()))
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


class Tunnel(BaseHTTPRequestHandler):
    """A proxy that opens no connection and remembers the ones asked for."""
    def log_message(self,*args):
        pass

    def do_CONNECT(self):
        self.server.asked.append(self.path)
        self.send_error(502)


class Mixed(unittest.TestCase):
    attributes = 'Path=/; Expires=; Max-Age={}; HttpOnly;{} SameSite=Lax'

    def setUp(self):
        self.servers = os.environ['SERVER'], os.getenv('PEER') or os.environ['SERVER']
        self.issuer = self.listen(Issuer)
        self.issuer.url = 'http://127.0.0.1:'+str(self.issuer.server_port)
        self.proxy = self.listen(Tunnel)
        self.proxy.asked = []
        self.secret = secrets.token_hex(32)
        self.home = self.enterContext(tempfile.TemporaryDirectory())

    def listen(self,handler):
        server = ThreadingHTTPServer(('127.0.0.1',0),handler)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        Thread(target=server.serve_forever,daemon=True).start()
        return server

    def up(self,binary,**settings):
        proxy = 'http://127.0.0.1:'+str(self.proxy.server_port)
        return serve(binary,Path(self.home),self.secret,settings=dict(
            OIDC_CLIENT_ID='web',OIDC_CLIENT_SECRET=SECRET,OIDC_DISCOVERY_URL=self.issuer.url+'/discovery',
            GOOGLE_CLIENT_ID='web',GOOGLE_CLIENT_SECRET=SECRET,GITHUB_CLIENT_ID='web',GITHUB_CLIENT_SECRET=SECRET,
            HTTPS_PROXY=proxy,**{'APP_BASE_URL':'http://traceway.test',**settings}))

    def visit(self,c,path,jar):
        """One request of a browser holding these cookies. Returns where it is sent."""
        conn = HTTPConnection('127.0.0.1',c.conn.port,timeout=15)
        self.addCleanup(conn.close)
        conn.request('GET','/api/auth/'+path,headers={'Cookie':'; '.join(k+'='+v for k,v in jar.items())} if jar else {})
        r = conn.getresponse()
        r.read()
        self.cookies = []
        for line in r.headers.get_all('Set-Cookie') or []:
            pair, _, rest = line.partition('; ')
            name, _, value = pair.partition('=')
            self.cookies.append('; '.join('Expires=' if a.startswith('Expires=') else a for a in rest.split('; ')))
            if value:
                jar[name] = value
            else:
                jar.pop(name,None)
        return r.status, urlsplit(r.getheader('Location'))

    def begin(self,c,jar,provider='oidc'):
        status, to = self.visit(c,'start/'+provider,jar)
        self.assertEqual(status,307)
        return parse_qs(to.query)['state'][0]

    def finish(self,c,jar,state,provider='oidc',code='example'):
        status, to = self.visit(c,'callback/'+provider+'?'+urlencode(dict(state=state,code=code)),jar)
        self.assertEqual(status,303)
        return to

    def refused(self,c,jar,state,reason='oauth_failed',**kw):
        to = self.finish(c,jar,state,**kw)
        self.assertEqual((to.path,to.query),('/login','error='+reason))

    def signed_in(self,c,jar,state):
        to = self.finish(c,jar,state)
        self.assertEqual(to.path,'/auth/callback',to.query)
        self.assertEqual(jar,{})
        result = parse_qs(to.fragment)
        return result['token'][0], result['needsSetup'][0]

    @unittest.skipUnless(CLICKHOUSE,'two servers need PostgreSQL (tests/storage.py case)')
    def test_finish_elsewhere(self):
        s = json.loads(os.environ['TEST_DATABASES'])
        env = dict(PATH=os.environ['PATH'],PGPASSWORD=s['POSTGRES_PASSWORD'],PGHOST=s['POSTGRES_HOST'],
                   PGPORT=str(s['POSTGRES_PORT']),PGUSER=s['POSTGRES_USERNAME'],PGDATABASE=s['POSTGRES_DATABASE'])
        with self.up(self.servers[0]) as a, self.up(self.servers[1]) as b:
            for start, end in ((a,b),(b,a)):
                with self.subTest(start=self.servers[start is b],end=self.servers[end is b]):
                    self.finish_elsewhere(start,end,env)

    def finish_elsewhere(self,start,end,env):
        jar = {}
        state = self.begin(start,jar)
        self.assertEqual(self.cookies,[self.attributes.format(600,'')])
        used = dict(jar)
        # Neither an address without a code nor a cookie that was changed uses the sign-in up.
        self.refused(end,dict(jar),state,code='')
        self.refused(end,{},state)
        (name, value), = jar.items()
        self.refused(end,{name:value[:40]+('A' if value[40]!='A' else 'B')+value[41:]},state)
        token, _ = self.signed_in(end,jar,state)
        self.assertEqual(self.cookies[-1],self.attributes.format(0,''))
        for c in (start,end):
            c.call('GET','me/invitations',token=token)
            self.refused(c,dict(used),state)

        state = self.begin(start,jar)
        used = dict(jar)
        self.refused(end,jar,state[:-4]+'AA==')
        self.refused(end,used,state)

        jar = {}
        state = self.begin(start,jar)
        subprocess.run(['psql','-qX','-c',"UPDATE oauth_sessions SET expires_at=now()"],env=env,check=True)
        self.refused(end,jar,state)

        # The other providers have fixed addresses: asking for a token is as far as this goes.
        for provider, host in (('google','oauth2.googleapis.com'),('github','github.com')):
            jar = {}
            state = self.begin(start,jar,provider)
            self.proxy.asked.clear()
            self.refused(end,dict(jar),state+'A',provider=provider)
            self.assertEqual(self.proxy.asked,[])
            jar = {}
            state = self.begin(start,jar,provider)
            self.refused(end,jar,state,provider=provider)
            self.assertIn(host+':443',self.proxy.asked)

    @unittest.skipUnless(CLICKHOUSE,'two servers need PostgreSQL (tests/storage.py case)')
    def test_setup_and_invitations(self):
        with self.up(self.servers[0],OAUTH_SESSION_SECRET='another-'*8) as a, \
                self.up(self.servers[1],OAUTH_SESSION_SECRET='another-'*8) as b:
            jar = {}
            owner, needs = self.signed_in(b,jar,self.begin(a,jar))
            self.assertEqual(needs,'true')
            made = a.call('POST','auth/finish-setup',dict(organizationName='Lab',timezone='UTC'),token=owner,status=201)
            org = made['organizations'][0]['id']
            for start, end in ((a,b),(b,a)):
                self.issuer.user = 'guest'+str(end.conn.port)
                self.refused(end,jar,self.begin(start,jar),'invite_required')
                start.call('POST',f'organizations/{org}/invitations',dict(email=self.issuer.user+'@example.net',role='user'),
                           token=owner,status=201)
                guest, needs = self.signed_in(end,jar,self.begin(start,jar))
                self.assertEqual(needs,'true')
                invitation, = start.call('GET','me/invitations',token=guest)['invitations']
                joined = end.call('POST',f"me/invitations/{invitation['id']}/accept",token=guest)
                self.assertEqual([o['id'] for o in joined['organizations']],[org])
                self.assertEqual(self.signed_in(end,jar,self.begin(start,jar))[1],'false')

    def test_finish_after_a_switch(self):
        for start, end in (self.servers,self.servers[::-1]):
            with self.subTest(start=start,end=end):
                jar = {}
                with self.up(start,APP_BASE_URL='https://traceway.test') as c:
                    state = self.begin(c,jar)
                    self.assertEqual(self.cookies,[self.attributes.format(600,' Secure;')])
                with self.up(end,APP_BASE_URL='https://traceway.test') as c:
                    self.signed_in(c,jar,state)
                    self.assertEqual(self.cookies[-1],self.attributes.format(0,' Secure;'))


if __name__ == '__main__':
    unittest.main()
