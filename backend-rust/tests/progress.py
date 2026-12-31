"""Replay reasons and SDK capture progress from OTLP."""
from uuid import uuid4
import json
import time
import unittest
from server import AT, PAGE, TRACE, WINDOW, fresh, iso


def attributes(fields):
    return [dict(key=k,value=dict(stringValue=v)) for k,v in fields.items()]


class Progress(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register(framework='react')

    def test_receive(self):
        c = self.c
        path = 'sdk-config/captures'
        def capture(label):
            row = c.call('POST',path,dict(label=label,target=dict(kind='user',value=label),
                         durationMinutes=10),status=201,scoped=True)
            return row['id']
        a,b,d = [capture(name) for name in ('log','span','invalid')]
        def ids(raw):
            return attributes({'traceway.capture.ids':raw})
        records = [dict(timeUnixNano=str(AT*10**9),attributes=ids(raw)) for raw in
                   [json.dumps([a,a,'bad']),d,json.dumps([d,'x'*4096])]]
        c.call('POST','otel/v1/logs',dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=records)])]),token=c.ingest)
        span = dict(name='capture',traceId=TRACE,spanId=TRACE[:16],startTimeUnixNano=str(AT*10**9),
                    endTimeUnixNano=str((AT+1)*10**9),attributes=ids(json.dumps([b])))
        c.call('POST','otel/v1/traces',dict(resourceSpans=[dict(scopeSpans=[dict(spans=[span])])]),token=c.ingest)
        for _ in range(50):
            rows={v['id']:v for v in c.call('GET',path,scoped=True)['data']}
            if all(rows[k].get('receivedAt') for k in (a,b)):
                break
            time.sleep(.1)
        for k in (a,b):
            self.assertEqual(rows[k]['status'],'Collecting')
            self.assertTrue(rows[k]['receivedAt'])
        self.assertFalse(rows[d].get('receivedAt'))

    def test_step_labels(self):
        body = dict(key='body', op='contains', value='x')
        cases = [(dict(event=dict(type='click', value='#pay')), 'click(#pay)'),
                 (dict(body, event=None), 'body contains x'),
                 (dict(body, value=None, values=None, op='exists'), 'body exists'),
                 (dict(key='http.status', op='gte', value=1000000), 'http.status gte 1e+06'),
                 (dict(key='http.status', op='in', values=[500, 502.5, 'x', True]), 'http.status in [500 502.5 x true]'),
                 (dict(key='http.status', op='eq', value='500', values=[]), 'http.status eq 500'),
                 (dict(all=[body, dict(event=None, **{'not': body})], any=None), '(body contains x and not body contains x)'),
                 (dict(any=[body, dict(key='event.name', op='eq', value='exception')], all=None), '(body contains x or exception)')]
        sid = str(uuid4())
        records = [dict(timeUnixNano=str((AT+i)*10**9), eventName='traceway.trigger.fired', attributes=attributes({
                        'session.id': sid, 'traceway.trigger.replay': 'true', 'traceway.trigger.id': f'case-{i}',
                        'traceway.trigger.steps': json.dumps([dict(match=match)])})) for i, (match, _) in enumerate(cases)]
        self.c.call('POST', 'otel/v1/logs', dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=records)])]), token=self.c.ingest)
        found = {r['triggerId']: r['sequence'] for r in self.c.call('GET', 'sessions/recording-reasons', scoped=True)['reasons']}
        self.assertEqual(found, {f'case-{i}': label for i, (_, label) in enumerate(cases)})

    def test_reasons(self):
        c = self.c
        sid=str(uuid4())
        def event(t,ev,**fields):
            return dict(timeUnixNano=str((AT+t)*10**9),eventName=ev,attributes=attributes({'session.id':sid,**fields}))
        def trigger(t,raw,replay='true'):
            return event(t,'traceway.trigger.fired',**{'traceway.trigger.replay':replay,'traceway.trigger.id':'test',
                         'traceway.trigger.name':'Replay','traceway.trigger.steps':raw})
        steps=json.dumps([{'match':{'key':'event.name','op':'eq','value':'exception'}}])
        records=[event(0,'session.start'),trigger(1,steps),trigger(1,steps),trigger(2,'bad'),trigger(3,steps,'false')]
        c.call('POST','otel/v1/logs',dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=records)])]),token=c.ingest)
        expected=[dict(triggerId='test',name='Replay',sequence='exception',firedAt=iso(AT+1),
                       revision='b61ef3e3962205f72c9c6f79c64da953764ded65d94ec0ffca3193cd686c5c0a')]
        self.assertEqual(c.call('GET','sessions/recording-reasons',scoped=True)['reasons'],expected)
        session,=c.call('POST','sessions',{**PAGE,**WINDOW},scoped=True)['data']
        self.assertEqual(session['recordingReasons'],expected)
        detail=c.call("POST","sessions/"+sid,WINDOW,scoped=True)
        self.assertEqual(detail["session"]["recordingReasons"],expected)
        self.assertFalse(session['hasRecording'])
        def find(status=200, **kw):
            return c.call('POST','sessions',{**PAGE,**WINDOW,**kw},scoped=True,status=status)
        def rule(name,settings):
            return c.call('POST','sdk-config/rules',dict(name=name,settings=settings),status=201,scoped=True)['id']
        a=rule("Triggered",dict(triggers=[dict(id="test",enabled=False)]))
        b=rule("Other",dict(enabled=False))
        self.assertEqual(find(ruleId=a)["data"],[session])
        self.assertFalse(find(ruleId=b)["data"])
        self.assertFalse(find(ruleId=a,triggerId="other")["data"])
        self.assertEqual(find(triggerId="test",search=" "+sid.upper()+" ")["data"],[session])
        self.assertEqual(find(422,triggerId="a"*65)["error"],"Invalid trigger ID")
        self.assertEqual(find(422,ruleId=987)["error"],"The rule to filter by no longer exists")


if __name__ == '__main__':
    unittest.main()
