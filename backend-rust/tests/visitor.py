import json
import unittest
from urllib.parse import urlencode
from uuid import UUID

from server import AT, fresh, iso


class Visitor(unittest.TestCase):
    def test_paths(self):
        c = self.enterContext(fresh())
        c.register()
        records = []
        def event(i, n, route='', name='page_view', **attrs):
            attrs.update({'session.id':str(UUID(int=i)), 'http.route':route})
            records.append(dict(eventName=name, timeUnixNano=str((AT+n)*10**9),
                                attributes=[dict(key=k,value=dict(stringValue=v)) for k,v in attrs.items()]))
        for i in range(1,9):
            event(i, 0, f'/{i}')
            event(i, 1, '/pay')
        event(1, 2, name='buy', code='South')
        event(1, 3, name='session.end')
        event(2, 3, name='session.end')
        event(2, 4, '/retry')
        event(3, -10, name='session.start')
        c.call('POST','otel/v1/logs',dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=records)])]),token=c.ingest)
        def paths(status=200, **extra):
            q = urlencode({'from':iso(AT-1),'to':iso(AT+20),**extra},doseq=True)
            return c.call('GET','visitor-paths?'+q,status=status,scoped=True)
        graph = paths()
        self.assertEqual(graph['sessions'],7)
        self.assertEqual(graph['nodes'][6],dict(kind='other',sessions=1,step=1))
        self.assertEqual(graph['nodes'][-1],dict(kind='exit',sessions=1,step=3))
        self.assertEqual(paths(event='buy')['links'],[dict(source=0,target=1,sessions=1),dict(source=1,target=2,sessions=1)])
        south = json.dumps(dict(key='code',contains=True,value='sou'))
        exclude = json.dumps(dict(key='http.route',exclude=True,value='/pay'))
        self.assertEqual(paths(filter=south)['sessions'],1)
        self.assertEqual(paths(filter=[south,exclude])['sessions'],0)
        self.assertEqual(paths(suggest='values',key='code')['suggestions'],['South'])
        self.assertEqual(paths(suggest='keys')['suggestions'][0],'event.name')
        paths(depth='3',status=400)
        paths(filter=[south]*17,status=400)
        paths(to=iso(AT+86400*91),status=422)


if __name__ == '__main__':
    unittest.main()
