"""Block one upload to distinguish admission from durable object storage."""
import threading
from concurrent.futures import ThreadPoolExecutor
import time
import unittest
import uuid
from objects import Objects, ThreadingHTTPServer
from server import fresh,Client,logs


class Blocked(Objects):
    def do_PUT(self):
        self.server.arrival.set()
        self.server.release.wait(8)
        super().do_PUT()


class Uploads(unittest.TestCase):
    def test_pressure(self):
        with ThreadingHTTPServer(('127.0.0.1',0), Blocked) as s:
            s.arrival=threading.Event()
            s.release=threading.Event()
            s.objects={}
            s.requests=[]
            threading.Thread(target=s.serve_forever,args=(.01,),daemon=True).start()
            with fresh(STORAGE_TYPE='s3',S3_BUCKET='artifacts',S3_REGION='us-east-1',
                       S3_ACCESS_KEY='local-fixture',S3_SECRET_KEY='synthetic-secret',
                       S3_ENDPOINT=f'http://127.0.0.1:{s.server_port}',
                       SESSION_RECORDING_UPLOAD_WORKERS='1',SESSION_RECORDING_UPLOAD_QUEUE_SIZE='1') as c:
                c.register()
                session=str(uuid.uuid4())
                def send(index):
                    c.call('POST','recordings',dict(segments=[dict(sessionId=session,segmentIndex=index,
                        events=[dict(type=3)])]),token=c.ingest)
                try:
                    send(1)
                    self.assertTrue(s.arrival.wait(2))
                    send(2)
                    send(3)
                    self.assertEqual(s.objects,{})
                finally:
                    s.release.set()
                for _ in range(100):
                    if len(s.objects)>=2:
                        break
                    time.sleep(.025)
                time.sleep(.2)
                self.assertEqual(sorted(s.objects),[f'recordings/{c.project}/sessions/{session}/{i}.json' for i in [1,2]])
            s.shutdown()

    def test_symbols(self):
        with ThreadingHTTPServer(('127.0.0.1',0), Blocked) as s:
            s.arrival=threading.Event()
            s.release=threading.Event()
            s.objects={}
            s.requests=[]
            threading.Thread(target=s.serve_forever,args=(.01,),daemon=True).start()
            with fresh(STORAGE_TYPE='s3',S3_BUCKET='artifacts',S3_REGION='us-east-1',
                       S3_ACCESS_KEY='local-fixture',S3_SECRET_KEY='synthetic-secret',
                       S3_ENDPOINT=f'http://127.0.0.1:{s.server_port}',
                       UPLOAD_MAX_CONCURRENT='1') as c:
                c.register(framework="react")
                token=c.call("POST","projects/source-map-token",scoped=True)["sourceMapToken"]
                def send(name):
                    client=Client(c.conn.port)
                    try:
                        data=f'--x\r\nContent-Disposition: form-data; name="files"; filename="{name}.js"\r\n\r\ntest\r\n--x--\r\n'
                        return client.call("POST","sourcemaps/upload",data.encode(),token=token,
                            headers={"Content-Type":"multipart/form-data; boundary=x"})
                    finally:
                        client.conn.close()
                with ThreadPoolExecutor(2) as pool:
                    try:
                        first=pool.submit(send,"one")
                        self.assertTrue(s.arrival.wait(2))
                        s.arrival.clear()
                        second=pool.submit(send,"two")
                        c.call("POST","otel/v1/logs",logs(1),token=c.ingest)
                        self.assertFalse(s.arrival.wait(.4))
                    finally:
                        s.release.set()
                    self.assertEqual(first.result(),dict(uploaded=1))
                    self.assertEqual(second.result(),dict(uploaded=1))
                    self.assertTrue(s.arrival.is_set())
            s.shutdown()

    def test_disabled(self):
        with fresh(SESSION_RECORDING_UPLOAD_WORKERS='0') as c:
            c.register()
            c.call('POST','recordings',dict(segments=[dict(sessionId=str(uuid.uuid4()),segmentIndex=1,
                        events=[dict(type=3)])]),token=c.ingest)
            time.sleep(.4)
            self.assertFalse(any((c.directory/'storage'/'recordings').rglob('*.json')))


if __name__ == '__main__':
    unittest.main()
