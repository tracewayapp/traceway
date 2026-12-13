import unittest
from urllib.parse import urlencode

from server import AT, fresh, logs


class Fields(unittest.TestCase):
    def test_metadata(self):
        c=self.enterContext(fresh())
        c.register()
        c.call('POST','otel/v1/logs',logs(3),token=c.ingest)
        def request(endpoint,query='{service_name="orders"}',post=False,status=200):
            api=f"loki/{c.project}/loki/api/v1/{endpoint}"
            args=urlencode(dict(start=(AT-1)*10**9,end=(AT+5)*10**9,query=query))
            if post:
                return c.call('POST',api,args.encode(),headers={'Content-Type':'application/x-www-form-urlencoded'},status=status)
            return c.call('GET',api+'?'+args,status=status)
        for post in (False,True):
            self.assertEqual(request('index/stats',post=post),dict(streams=1,chunks=1,bytes=21,entries=3))
            self.assertEqual(request('index/stats','{service_name="other"}',post=post)['entries'],0)
        data=request('detected_fields')
        self.assertEqual(data['limit'],len(data['fields']))
        self.assertEqual([d['label'] for d in data['fields']],['detected_level','ms','region','scope_name','severity_number','severity_text','span_id','trace_id'])
        self.assertEqual(data['fields'][1],dict(label='ms',type='int',cardinality=3))
        self.assertEqual(request('detected_fields','{service_name="other"}')['fields'],[])
        self.assertEqual(request('detected_labels'),dict(detectedLabels=[]))
        self.assertEqual(request('patterns'),dict(status='success',data=[]))
        for endpoint,kind in [('index/volume','vector'),('index/volume_range','matrix')]:
            data=request(endpoint)['data']
            self.assertEqual(data['resultType'],kind)
            self.assertEqual(data['result'],[])
            self.assertEqual(data['stats']['summary']['totalLinesProcessed'],0)


if __name__=="__main__":
    unittest.main()
