"""PromQL rollup values, exact sample functions, and evaluation at bucket edges."""
import time
import unittest
from urllib.parse import urlencode

from server import AT, fresh, metrics


class Rollups(unittest.TestCase):
    def test_windows(self):
        c=self.enterContext(fresh())
        c.register()
        start=AT//60*60
        m=metrics()
        points=m['resourceMetrics'][0]['scopeMetrics'][0]['metrics'][0]['gauge']['dataPoints']
        for point,sec,value in zip(points,[1,5,59],[3,12,6]):
            point.update(timeUnixNano=str((start+sec)*10**9),asDouble=value)
        c.call('POST','otel/v1/metrics',m,token=c.ingest)
        root=f'prometheus/{c.project}/api/v1/'
        def results(expr,step=60,end=120):
            args=dict(query=expr,step=step,start=start,end=start+end)
            data=c.call('GET',root+'query_range?'+urlencode(args))['data']['result']
            return [[t-start,float(v)] for t,v in data[0]['values']] if data else []
        self.assertEqual(results('temp'),[[60,7],[120,7]])
        self.assertEqual(results('timestamp(temp)'),[[60,start+60],[120,start+60]])
        self.assertEqual(results('temp',30),[[30,12],[60,6],[90,6],[120,6]])
        for name,value in [('max',12),('min',3),('avg',7),('count',3),('sum',21)]:
            with self.subTest(name=name):
                self.assertEqual(results(name+'_over_time(temp[5m])'),[[60,value],[120,value]])
        self.assertEqual(results('max_over_time(temp[5m])-min_over_time(temp[5m])'),[[60,9],[120,9]])
        self.assertEqual(results('last_over_time(temp[2m])'),[[60,6],[120,6]])
        self.assertEqual(results('last_over_time(temp[5m])'),[[60,7],[120,7]])
        for _ in range(60):
            if 'temp' in c.call('GET',root+'metadata')['data']:
                break
            time.sleep(.1)
        c.call('PUT','metrics/registry',dict(name='temp',metricType='counter'),scoped=True)
        self.assertEqual(results('temp'),[[60,12],[120,12]])


if __name__=='__main__':
    unittest.main()
