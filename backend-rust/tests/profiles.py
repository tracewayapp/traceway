"""Small profiles with duplicate leaf samples, filtered labels and inline frames."""
import gzip
import unittest
from server import AT, PAGE, WINDOW, fresh, iso


def varint(n):
    return bytes([n]) if n < 128 else bytes([128 | (n & 127)]) + varint(n >> 7)


def field(i, x):
    if isinstance(x, int):
        return varint(i * 8) + varint(x)
    return varint(i * 8 + 2) + varint(len(x)) + x


def pprof():
    table = [b"", b"cpu", b"nanoseconds", b"root", b"leaf", b"endpoint", b"checkout", b"secret"]
    def sample(n):
        return field(2, field(1, b'\x02\x01') + field(2, varint(n)) +
                     b''.join(field(3, field(1, i) + field(2, 6)) for i in [5, 7]))
    return (field(1, field(1, 1) + field(2, 2)) + sample(15) + sample(60) +
            b''.join(field(4, field(1, i) + field(4, field(1, i))) +
                     field(5, field(1, i) + field(2, i+2)) for i in [1, 2]) +
            b''.join(field(6, s) for s in table) + field(9, AT*10**9) + field(10, 10**9))


def otlp():
    return dict(dictionary=dict(stringTable=["", "goroutines", "count", "work"],
                                functionTable=[{}, dict(nameStrindex=3)],
                                locationTable=[{}, dict(lines=[dict(functionIndex=1)])],
                                stackTable=[{}, dict(locationIndices=[1])]),
                resourceProfiles=[dict(resource=dict(attributes=[
                    dict(key="service.name", value=dict(stringValue="shop"))]),
                    scopeProfiles=[dict(profiles=[dict(
                        sampleType=dict(typeStrindex=1, unitStrindex=2),
                        timeUnixNano=str(AT*10**9), samples=[dict(stackIndex=1, values=["3", "5"])])])])])


class Profiles(unittest.TestCase):
    def test_ingest(self):
        c = self.enterContext(fresh())
        c.register()
        c.call('POST', 'profiles/ingest?service=shop&appVersion=v1&serverName=host',
               gzip.compress(pprof()), token=c.ingest,
               headers={'Content-Type':'application/octet-stream','Content-Encoding':'gzip'})
        c.call('POST', 'otel/v1development/profiles', otlp(), token=c.ingest)
        def read(path, status=200, **extra):
            return c.call('POST','profiles/'+path, {**WINDOW, **PAGE, 'serviceName':'shop',
                          'type':'cpu', 'intervalMinutes':1, **extra}, scoped=True,status=status)
        groups = {r['type']: r for r in read('grouped')['data']}
        self.assertEqual(groups['cpu']['sampleCount'], 1)
        self.assertEqual(sum(groups['cpu']['sparkline']), 75)
        self.assertEqual(groups['goroutines']['totalValue'], 8)
        self.assertEqual(read('types'), [dict(type='cpu', unit='nanoseconds', isGauge=False),
                                        dict(type='goroutines', unit='count', isGauge=True)])
        series = read('series')
        self.assertEqual(series[0]['value'], 75)
        self.assertEqual(read('series', normalize=True)[0]['value'], 1.25)
        self.assertEqual(read('series', type='goroutines', isGauge=True)[0]['value'], 8)
        self.assertEqual(read('labels'), {'endpoint':['checkout']})
        self.assertEqual(read('series/breakdown', dimension='server_name'), [dict(key='host',points=series)])
        self.assertEqual(read('dimensions'), dict(appVersions=['v1'], serverNames=['host']))
        self.assertEqual(read('top')[0], dict(name='leaf', flat=75, cum=75, flatPct=100, cumPct=100))
        self.assertEqual(read('flamegraph')['children'][0]['children'][0], {'name':'leaf','value':75,'self':75})
        download = read('pprof')
        self.assertIn(b'leaf', gzip.decompress(download))
        c.call('POST','profiles/ingest?service=copy',download,token=c.ingest,
               headers={'Content-Type':'application/octet-stream'})
        recent = dict(fromDate=WINDOW['fromDate'], toDate=iso(AT + 3600))
        self.assertEqual(read('top',serviceName='copy',**recent)[0]['flat'],75)
        read('pprof',serverName='missing',status=404)
        read('series',labels={'secret':'checkout'},status=400)
        c.call('POST','profiles/ingest',b'bad',status=400,token=c.ingest)


if __name__ == '__main__':
    unittest.main()
