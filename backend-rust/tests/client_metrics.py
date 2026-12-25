"""Client metrics from legacy browser log events and aggregated OTLP batches."""
from server import AT, fresh, iso, metrics
from progress import attributes
from uuid import uuid4
import time
import unittest


class ClientMetrics(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh(CLIENT_METRICS_FLUSH_SECONDS='1'))
        self.c.register(framework='react')

    def query(self,name,agg,**kw):
        return self.c.call('POST','metrics/query',{'from':iso(AT-120),'to':iso(AT+120),'wholeRange':True,
               'queries':[dict(name=name,aggregation=agg,**kw)]},scoped=True)['results'][0]

    def wait(self,name):
        for _ in range(70):
            if self.query(name,'count')['series']:
                break
            time.sleep(.2)
        return {r['name']:r for r in self.c.call('GET','metrics/discover',scoped=True)['metrics']}

    def test_events(self):
        def event(name,fields):
            return dict(eventName='browser.'+name,timeUnixNano=str(AT*10**9),
                    attributes=attributes({'browser.'+name+'.'+k:v for k,v in fields.items()}|
                        {'url.full':'https://example.test/items/12345?secret=x#cart'}))
        rows=[event('web_vital',dict(name='LCP',value='500',rating='good')),
              event('web_vital',dict(name='bad',value='6')),
              event('long_task',dict(duration='99999',type='longtask')),
              event('route_timing',dict(duration='-1')),
              event('navigation_timing',dict(load_event_end='334',dom_content_loaded_event_end='200'))]
        attrs={'service.name':'ui','browser.name':'Chrome','user.id':'secret'}
        for extra in [{},{'traceway.metrics':'aggregated'}]:
            self.c.call('POST','otel/v1/logs',dict(resourceLogs=[dict(resource=dict(attributes=attributes(attrs|extra)),
                    scopeLogs=[dict(logRecords=rows)])]),token=self.c.ingest)
        name='browser.web_vital.lcp'
        seen=self.wait(name)
        self.assertEqual(set(seen),{name,'browser.long_task.duration','browser.page_load.duration','browser.page_load.dom_content_loaded'})
        self.assertEqual(sorted(seen[name]['tagKeys']),['browser.name','rating','server_name','url.path'])
        self.assertEqual(self.query(name,'sum',groupBy='url.path')['series']['/items/:id'][0]['value'],500)
        self.assertEqual(self.query('browser.long_task.duration','max')['series']['__all__'][0]['value'],60000)
        self.assertEqual(self.c.query()['pagination']['total'],10)

    def test_client(self):
        name='app.start.duration'
        sid=str(uuid4())
        now=str(AT*10**9)
        point=dict(timeUnixNano=now,count='1',sum=25,min=25,max=25,explicitBounds=[25],bucketCounts=['1','0'],
                   attributes=attributes(dict(start_type='cold',screen='Home',private='id')),
                   exemplars=[dict(timeUnixNano=now,asDouble=25,filteredAttributes=attributes({'session.id':sid,'traceway.target':'app'}))])
        rows=[dict(name=name,histogram=dict(aggregationTemporality=1,dataPoints=[point])),
              dict(name='app.screen.ttid',histogram=dict(aggregationTemporality=2,dataPoints=[point])),
              dict(name='browser.bad',histogram=dict(aggregationTemporality=1,dataPoints=[point])),
              dict(name='app.session',sum=dict(aggregationTemporality=1,isMonotonic=True,dataPoints=[dict(timeUnixNano=now,asDouble=3)]))]
        for retry in ['false','true']:
            res=attributes({'traceway.sample_rate':'0.5','traceway.batch_id':'batch-1','traceway.retry':retry})
            self.c.call('POST','otel/v1/metrics',dict(resourceMetrics=[dict(resource=dict(attributes=res),
                       scopeMetrics=[dict(metrics=rows)])]),token=self.c.ingest)
        self.c.call('POST','otel/v1/metrics',metrics(),token=self.c.ingest)
        self.c.call('POST','otel/v1/metrics',b' '*65537,status=413,token=self.c.ingest)
        seen=self.wait(name)
        self.assertEqual(set(seen),{name,'app.session'})
        self.assertEqual(sorted(seen[name]['tagKeys']),['screen','start_type'])
        self.assertEqual(self.query(name,'count')['series']['__all__'][0]['value'],2)
        self.assertEqual(self.query('app.session','sum')['series']['__all__'][0]['value'],6)
        ex,=self.c.call('POST','metrics/exemplars',{'name':name,'from':iso(AT-120),'to':iso(AT+120)},scoped=True)['exemplars']
        self.assertEqual((ex['target'],ex['sessionId'],ex['value']),('app',sid,25))

    def test_exemplars(self):
        name='app.start.duration'
        hour=AT-300 if AT//3600!=(AT+60)//3600 else AT
        def send(screen,rows):
            points=[dict(timeUnixNano=str(at*10**9),count='1',sum=9,min=9,max=9,explicitBounds=[25],bucketCounts=['1','0'],
                         attributes=attributes(dict(screen=screen)),
                         exemplars=[dict(timeUnixNano='1',asDouble=value,filteredAttributes=attributes(
                             {'session.id':str(uuid4()),'traceway.target':str(value)}))]) for at,value in rows]
            self.c.call('POST','otel/v1/metrics',dict(resourceMetrics=[dict(scopeMetrics=[dict(metrics=[
                dict(name=name,histogram=dict(aggregationTemporality=1,dataPoints=points))])])]),token=self.c.ingest)
        def stored():
            rows=self.c.call('POST','metrics/exemplars',{'name':name,'from':iso(AT-600),'to':iso(AT+120)},scoped=True)['exemplars']
            return [(r['dims']['screen'],r['value'],r['recordedAt'],r['target']) for r in rows]
        send('Home',[(hour+5,9),(hour+7,4)])
        send('Cart',[(hour+5,1)])
        for _ in range(70):
            if len(stored())==3:
                break
            time.sleep(.2)
        # The hour's first three stay, whatever is worse later and however often they are written.
        send('Home',[(hour+50,2),(hour+51,99),(hour+52,50)])
        send('Cart',[(hour+50,3)])
        for _ in range(70):
            if len(stored())==5:
                break
            time.sleep(.2)
        self.assertEqual(stored(),[(screen,value,iso(hour+at),str(value)) for screen,value,at in
                         [('Home',9,5),('Home',4,7),('Cart',3,50),('Home',2,50),('Cart',1,5)]])


if __name__ == '__main__':
    unittest.main()
