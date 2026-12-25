"""Re-run storage workflows against a disposable loopback S3 transport."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import threading
import time
import unittest
from urllib.parse import unquote, urlsplit, parse_qs


class Objects(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def request_key(self):
        path=urlsplit(self.path)
        query=parse_qs(path.query)
        signed=self.headers.get('Authorization','').startswith('AWS4-HMAC-SHA256 Credential=local-fixture/')
        signed|=query.get('X-Amz-Credential',[''])[0].startswith('local-fixture/') and 'X-Amz-Signature' in query
        if not signed or not path.path.startswith('/artifacts/'):
            print('Invalid S3 request',self.command,path.path,sorted(query),signed)
            self.server.invalid=True
        key=unquote(path.path[len('/artifacts/'):])
        self.server.requests.append((self.command,key))
        return key

    def do_GET(self):
        key=self.request_key()
        found=key in self.server.objects
        data=self.server.objects[key] if found else b'<Error><Code>NoSuchKey</Code></Error>'
        self.send_response(200 if found else 404)
        self.send_header('Content-Length',str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_PUT(self):
        key=self.request_key()
        self.server.objects[key]=self.rfile.read(int(self.headers['Content-Length']))
        self.send_response(200)
        self.send_header('ETag','"test"')
        self.end_headers()

    def do_DELETE(self):
        self.server.objects.pop(self.request_key(),None)
        self.send_response(204)
        self.end_headers()


class Delayed(Objects):
    def do_GET(self):
        time.sleep(self.server.delay)
        super().do_GET()


class Slow(unittest.TestCase):
    """An upload whose stacks need files from a slow bucket holds up no other upload."""

    def test_uploads(self):
        from server import AT, fresh, iso, logs
        stack='Error: boom\n'+''.join(f'    at f (https://site.test/NAME{i}.js:1:{i+1})\n' for i in range(4))
        text=lambda key,value: dict(key=key,value=dict(stringValue=value))
        resource=dict(attributes=[text('service.name','web'),text('telemetry.sdk.language','webjs')])
        error=lambda name: [text('exception.type','Error'),text('exception.message','boom'),
                            text('exception.stacktrace',stack.replace('NAME',name))]
        uploads={
            'report': ('report',dict(collectionFrames=[dict(stackTraces=[dict(recordedAt=iso(AT),stackTrace=
                'Error: boom\n'+''.join(f'f()\n    https://site.test/n{i}.js:1:{i+1}\n' for i in range(4)),debugIds={})])])),
            'logs': ('otel/v1/logs',dict(resourceLogs=[dict(resource=resource,scopeLogs=[dict(logRecords=[
                dict(timeUnixNano=str(AT*10**9),eventName='exception',attributes=error('l'))])])])),
            'traces': ('otel/v1/traces',dict(resourceSpans=[dict(resource=resource,scopeSpans=[dict(spans=[
                dict(traceId='a'*32,spanId='b'*16,name='load',kind=3,startTimeUnixNano=str(AT*10**9),
                     endTimeUnixNano=str(AT*10**9+1),events=[dict(name='exception',timeUnixNano=str(AT*10**9),
                                                                attributes=error('t'))])])])])),
        }
        with fresh() as c:
            c.register(framework='react')
            c.call('POST','projects/source-map-token',scoped=True)
            for name,(path,body) in uploads.items():
                with self.subTest(name):
                    self.server.delay=.25
                    took=[]
                    def upload():
                        other=type(c)(c.conn.port)
                        started=time.time()
                        other.call('POST',path,body,token=c.ingest)
                        took.append(time.time()-started)
                        other.conn.close()
                    thread=threading.Thread(target=upload)
                    thread.start()
                    time.sleep(.5)
                    started=time.time()
                    c.call('POST','otel/v1/logs',logs(1),token=c.ingest)
                    waited=time.time()-started
                    thread.join()
                    self.server.delay=0
                    self.assertGreater(took[0],1,'the bucket was not asked')
                    self.assertLess(waited,.5)


if __name__ == '__main__':
    with ThreadingHTTPServer(('127.0.0.2',0),Delayed) as s:
        s.objects={}
        s.requests=[]
        s.invalid=False
        s.delay=0
        Slow.server=s
        threading.Thread(target=s.serve_forever,args=(.01,),daemon=True).start()
        os.environ['TEST_DATABASES']=json.dumps(dict(PROFILE_ARCHIVE_RAW='true',STORAGE_TYPE='s3',S3_BUCKET='artifacts',
                S3_REGION='us-east-1',S3_ACCESS_KEY='local-fixture',S3_SECRET_KEY='synthetic-secret',
                S3_ENDPOINT=f'http://127.0.0.2:{s.server_port}'))
        cases=['symbols.Symbols.test_debug_id_and_rotation','status_pages.Status.test_history',
               'ai.Calls.test_grouping','details.Details.test_sessions','dwarf.Dwarf.test_ios',
               'runner.Runner.test_remote','profiles.Profiles.test_ingest']
        suite=unittest.defaultTestLoader.loadTestsFromNames(cases)
        suite.addTest(Slow('test_uploads'))
        result=unittest.TextTestRunner().run(suite)
        s.shutdown()
        dirs={key.split('/')[0] for method,key in s.requests if method=='PUT'}
        print('Storage directories',sorted(dirs))
        assert not s.invalid and result.wasSuccessful()
        assert {'sourcemaps','statuspages','ai-traces','recordings','iossymbols','synthetics','profiles'}<=dirs
