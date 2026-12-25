"""PromQL rollup values, exact sample functions, and evaluation at bucket edges."""
import time
import unittest
from urllib.parse import urlencode

from server import AT, CLICKHOUSE, clickhouse, fresh, iso, metrics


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

    @unittest.skipUnless(CLICKHOUSE,'needs ClickHouse (tests/storage.py case)')
    def test_what_go_left_on_clickhouse(self):
        """It stored tags in any order, and values that are no numbers."""
        c=self.enterContext(fresh())
        c.register()
        now=int(time.time())
        # An upload registers the metric.
        m=metrics()
        metric=m['resourceMetrics'][0]['scopeMetrics'][0]['metrics'][0]
        metric.update(name='orders')
        metric['gauge']['dataPoints']=[dict(timeUnixNano=str((now-7200)*10**9),asDouble=1)]
        c.call('POST','otel/v1/metrics',m,token=c.ingest)
        for _ in range(60):
            if 'orders' in c.call('GET',f'prometheus/{c.project}/api/v1/metadata')['data']:
                break
            time.sleep(.1)
        rows=[]
        for i in range(40):
            tags=['room','A','host','x'] if i%2 else ['host','x','room','A']
            at=f"fromUnixTimestamp64Milli({(now-(40-i)*15)*1000})"
            rows+=[f"('{c.project}','orders',{1000+i*5},map({','.join(map(repr,tags))}),{at})",
                   f"('{c.project}','ratio',{'nan' if i%2 else 'inf' if i==20 else 0.5},map('room','A'),{at})"]
        clickhouse('INSERT INTO metric_points (project_id,name,value,tags,recorded_at) VALUES '+','.join(rows))
        def results(query):
            path=f'prometheus/{c.project}/api/v1/query?'+urlencode(dict(query=query,time=now))
            return [row['value'][1] for row in c.call('GET',path)['data']['result']]
        self.assertEqual(results('orders'),['1195'])
        self.assertEqual(results('count(orders)'),['1'])
        c.call('PUT','metrics/registry',dict(name='orders',metricType='counter'),scoped=True)
        self.assertEqual(results('orders'),['1195'])
        rate,=results('rate(orders[5m])')
        self.assertAlmostEqual(float(rate),1/3,places=3)
        self.assertEqual(results('ratio'),['NaN'])
        self.assertEqual(results('count_over_time(ratio[5m])'),['19'])
        objective=dict(sliKind='metric',sliConfig=dict(type='promql',query='rate(orders[5m])',operator='gte',threshold=0),
                       bucketMinutes=1,targetPercent=90,windowDays=7,name='Orders')
        self.assertGreater(c.call('POST','slos/preview',objective,scoped=True)['total'],0)
        def widget(name,**extra):
            query=dict(name=name,aggregation='avg',**extra)
            body=dict(queries=[query,dict(name='orders',aggregation='max')],intervalMinutes=1,
                      **{'from':iso(now-600),'to':iso(now)})
            return c.call('POST','metrics/query',body,scoped=True)
        self.assertIn('1195',str(widget('ratio')))


if __name__=='__main__':
    unittest.main()
