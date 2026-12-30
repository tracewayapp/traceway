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
            confirms = {} if self.user.startswith('unconfirmed') else dict(email_verified=True)
            self.send(dict(sub=self.user,email=self.user+'@example.net',name=self.user,**confirms))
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
        r.read()
        self.assertEqual(r.status,307)
        cookie = r.getheader('Set-Cookie').split(';')[0]
        location = r.getheader('Location')
        query = parse_qs(urlsplit(location).query)
        self.assertEqual(set(query),{'client_id','redirect_uri','response_type','scope','state'})
        self.assertEqual((query['client_id'],query['response_type'],query['scope']),(['web'],['code'],['openid email profile']))
        self.assertEqual(query['redirect_uri'],['http://127.0.0.1:'+str(c.conn.port)+'/api/auth/callback/oidc'])
        state = query['state'][0]
        self.assertGreaterEqual(len(state),43)
        path = '/api/auth/callback/oidc?'+urlencode(dict(state=state,code='example'))
        def callback():
            c.conn.request('GET',path,headers={'Cookie':cookie})
            r = c.conn.getresponse()
            r.read()
            self.assertEqual(r.status,303)
            return urlsplit(r.getheader('Location'))
        result = callback()
        self.assertEqual(result.path,'/auth/callback',result.query)
        again = callback()
        self.assertEqual((again.path,again.query),('/login','error=oauth_failed'))
        args = parse_qs(result.fragment)
        self.assertEqual(args['needsSetup'],['true'])
        c.token = args['token'][0]
        return c

    def test_setup(self):
        c = self.start()
        req = dict(organizationName='Lab',timezone='UTC',framework='opentelemetry',projectName='Store')
        data = c.call('POST','auth/finish-setup',req,status=201)
        self.assertEqual(data['project']['name'],'Store')
        self.assertEqual((data['project']['healthcheckPaths'],data['project']['role']),([],'owner'))
        self.assertEqual(data['projects'],[data['project']])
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
        self.assertEqual(set(org),{'id','name','role','timezone'})

    def test_authorization_endpoint_with_a_query(self):
        issuer = ThreadingHTTPServer(('127.0.0.1',0),Issuer)
        issuer.url = 'http://127.0.0.1:'+str(issuer.server_port)
        issuer.login = '/login \u00e9?tenant=a'
        self.addCleanup(issuer.server_close)
        self.addCleanup(issuer.shutdown)
        Thread(target=issuer.serve_forever,daemon=True).start()
        with fresh(OIDC_CLIENT_ID='web',OIDC_CLIENT_SECRET=SECRET,OIDC_DISCOVERY_URL=issuer.url+'/discovery') as c:
            c.conn.request('GET','/api/auth/start/oidc')
            r = c.conn.getresponse()
            r.read()
            self.assertEqual(r.status,307)
            url = urlsplit(r.getheader('Location'))
            self.assertEqual(url.path,'/login%20%C3%A9')
            query = parse_qs(url.query)
            self.assertEqual((query['tenant'],query['client_id'],query['response_type']),(['a'],['web'],['code']))


class Keys(unittest.TestCase):
    """The key set of a provider that signs with RS256 and publishes other kinds of keys as well."""
    OTHERS = [dict(kty='EC',crv='P-521',alg='ES512',kid='a',use='sig',x='AA',y='AA'),
              dict(kty='OKP',crv='X25519',kid='b',x='AA'),dict(kty='RSA',alg='RSA-OAEP-512',use='enc',kid='c',n='AQAB',e='AQAB')]

    def sign_in(self,own,others,kid):
        """Whether an ID token that names its key `kid` signs someone in."""
        with tempfile.TemporaryDirectory() as home:
            pem = Path(home)/'key.pem'
            openssl = lambda *args,**kw: subprocess.run(['openssl',*args],check=True,capture_output=True,**kw).stdout
            openssl('genrsa','-out',str(pem),'2048')
            modulus = bytes.fromhex(openssl('rsa','-in',str(pem),'-noout','-modulus').decode().strip().split('=')[1])
            def sign(jwt):
                return openssl('dgst','-sha256','-sign',str(pem),input=jwt)
            key = dict(kty='RSA',use='sig',n=encode(modulus).decode(),e='AQAB',**own)
            issuer = ThreadingHTTPServer(('127.0.0.1',0),Rs256)
            issuer.url = 'http://127.0.0.1:'+str(issuer.server_port)
            issuer.keys, issuer.sign, issuer.kid = [*others,key], sign, kid
            Thread(target=issuer.serve_forever,daemon=True).start()
            try:
                with fresh(OIDC_CLIENT_ID='web',OIDC_CLIENT_SECRET=SECRET,OIDC_DISCOVERY_URL=issuer.url+'/discovery') as c:
                    def get(path,**headers):
                        c.conn.request('GET',path,headers=headers)
                        r = c.conn.getresponse()
                        r.read()
                        return r
                    start = get('/api/auth/start/oidc')
                    state = parse_qs(urlsplit(start.getheader('Location')).query)['state'][0]
                    done = get('/api/auth/callback/oidc?'+urlencode(dict(state=state,code='x')),
                               Cookie=start.getheader('Set-Cookie').split(';')[0])
                    return urlsplit(done.getheader('Location')).path=='/auth/callback'
            finally:
                issuer.shutdown()
                issuer.server_close()

    def test_other_keys_beside_it(self):
        self.assertTrue(self.sign_in(dict(kid='own',alg='RS256'),self.OTHERS,'own'))
        self.assertTrue(self.sign_in(dict(kid='own'),self.OTHERS,None))
        self.assertTrue(self.sign_in({},[],None))

    def test_a_key_that_is_not_the_tokens(self):
        self.assertFalse(self.sign_in(dict(kid='own'),self.OTHERS,'other'))
        # Two could have signed it, and nothing says which.
        self.assertFalse(self.sign_in(dict(kid='own'),[dict(kty='RSA',kid='d',n='AQAB',e='AQAB')],None))


class Rs256(Issuer):
    def do_GET(self):
        url = self.server.url
        if self.path=='/keys':
            self.send(dict(keys=self.server.keys))
        elif self.path=='/discovery':
            self.send(dict(issuer=url,authorization_endpoint=url+'/login',token_endpoint=url+'/token',
                           userinfo_endpoint=url+'/userinfo',jwks_uri=url+'/keys'))
        else:
            super().do_GET()

    def do_POST(self):
        self.rfile.read(int(self.headers['content-length']))
        now = int(time.time())
        claims = dict(iss=self.server.url,sub=self.user,aud='web',exp=now+600,iat=now)
        header = dict(alg='RS256',typ='JWT',**({} if self.server.kid is None else dict(kid=self.server.kid)))
        jwt = encode(json.dumps(header).encode())+b'.'+encode(json.dumps(claims).encode())
        token = (jwt+b'.'+encode(self.server.sign(jwt))).decode()
        self.send(dict(access_token='local',token_type='Bearer',expires_in=600,id_token=token))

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

    def test_an_address_the_provider_does_not_confirm(self):
        """It is not enough to get into an account that exists."""
        self.issuer.user = 'unconfirmed'
        account = dict(email='unconfirmed@example.net',password='sample-passphrase')
        for server in self.servers:
            with self.subTest(server=server), self.up(server) as c:
                if server is self.servers[0]:
                    c.call('POST','register',dict(account,name='Jo',organizationName='Lab',timezone='UTC'),status=201)
                jar = {}
                self.refused(c,jar,self.begin(c,jar),'oauth_email_unverified')
                self.assertTrue(c.call('POST','login',account)['token'])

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
