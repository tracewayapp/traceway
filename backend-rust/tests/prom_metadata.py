import time
import unittest
from urllib.parse import urlencode

from server import AT, fresh, metrics


class Metadata(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())
        self.c.register()
        self.api=f"prometheus/{self.c.project}/api/v1/"
        for name in ['load.avg','temp']:
            m=metrics()
            m['resourceMetrics'][0]['scopeMetrics'][0]['metrics'][0]['name']=name
            self.c.call('POST','otel/v1/metrics',m,token=self.c.ingest)
        for _ in range(60):
            if len(self.request("metadata")['data'])==2:
                break
            time.sleep(.1)

    def request(self,path,post=False,code=200,**q):
        args=urlencode(q,doseq=True)
        if post:
            return self.c.call('POST',self.api+path,args.encode(),status=code,
                    headers={'Content-Type':'application/x-www-form-urlencoded'})
        return self.c.call('GET',self.api+path+'?'+args,status=code)

    def test_selectors(self):
        both={'match[]':['{__name__="load.avg"}','temp']}
        for post in (True,False):
            rows=self.request('series',post,**both)['data']
            self.assertEqual(sorted(r['__name__'] for r in rows),['load.avg','temp'])
            data=self.request('label/__name__/values',**both)
            self.assertEqual(data["data"],['load.avg','temp'])
            data=self.request('series',post,limit=1,**both)
            self.assertEqual(len(data["data"]),1)
            self.assertEqual(data["warnings"],["results truncated due to limit"])
            for fields in [{'match[]':['temp']*101},dict(limit=-1),dict(start=AT,end=AT-20)]:
                self.assertEqual(self.request('labels',post,400,**fields)['errorType'],'bad_data')
        self.c.call('PUT','metrics/registry',dict(name='load.avg',description='test',metricType='gauge',unit='C'),scoped=True)
        self.assertEqual(self.request('metadata',metric='load_avg')['data'],
            {'load_avg':[dict(type='gauge',unit='C',help='test')]})
        self.assertEqual(list(self.request('metadata',limit=1)['data']),['load.avg'])
        for lookback,hits in [('1m',0),('10m',1)]:
            data=self.request('query',query='temp',time=AT+330,lookback_delta=lookback)
            self.assertEqual(len(data['data']['result']),hits)
        self.request('query',code=400,query='temp',time=AT+5,timeout='bad')
        self.request('query',code=400,query='temp',time=AT+5,lookback_delta='-1m')


if __name__=="__main__":
    unittest.main()
