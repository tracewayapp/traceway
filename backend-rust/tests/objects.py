"""Re-run storage workflows against a disposable loopback S3 transport."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import threading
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


if __name__ == '__main__':
    with ThreadingHTTPServer(('127.0.0.2',0),Objects) as s:
        s.objects={}
        s.requests=[]
        s.invalid=False
        threading.Thread(target=s.serve_forever,args=(.01,),daemon=True).start()
        os.environ['TEST_DATABASES']=json.dumps(dict(PROFILE_ARCHIVE_RAW='true',STORAGE_TYPE='s3',S3_BUCKET='artifacts',
                S3_REGION='us-east-1',S3_ACCESS_KEY='local-fixture',S3_SECRET_KEY='synthetic-secret',
                S3_ENDPOINT=f'http://127.0.0.2:{s.server_port}'))
        cases=['symbols.Symbols.test_debug_id_and_rotation','status_pages.Status.test_history',
               'ai.Calls.test_grouping','details.Details.test_sessions','dwarf.Dwarf.test_ios',
               'runner.Runner.test_remote','profiles.Profiles.test_ingest']
        result=unittest.TextTestRunner().run(unittest.defaultTestLoader.loadTestsFromNames(cases))
        s.shutdown()
        dirs={key.split('/')[0] for method,key in s.requests if method=='PUT'}
        print('Storage directories',sorted(dirs))
        assert not s.invalid and result.wasSuccessful()
        assert {'sourcemaps','statuspages','ai-traces','recordings','iossymbols','synthetics','profiles'}<=dirs
