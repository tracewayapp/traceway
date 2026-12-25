"""Small profiles with duplicate leaf samples, filtered labels and inline frames."""
import gzip
import os
from pathlib import Path
import tempfile
import time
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


def uploads():
    """Bodies in pprof's formats, and whether they can be read."""
    import struct
    strings = b''.join(field(6, s) for s in [b'', b'cpu', b'ns', b'main'])
    kind = field(1, field(1, 1) + field(2, 2))
    def sample(locs=b'\x01', vals=b'\x05'):
        return field(2, field(1, locs) + field(2, vals))
    def loc(i, fn=1):
        return field(4, field(1, i) + field(4, field(1, fn)))
    def fn(i, name=3):
        return field(5, field(1, i) + field(2, name))
    good = kind + sample() + loc(1) + fn(1) + strings
    z = gzip.compress(good)
    return [
        (good, True), (good + field(99, 5), True), (z, True), (z + gzip.compress(b''), True),
        # No profile, two of them, or one whose parts do not fit together.
        (b'', False), (b'bad', False), (b'x' * 70000, False),
        (good + field(9, 5) + field(9, 6), False), (good + b'\xff' * 11, False), (fn(1) + field(6, b'x'), False),
        (sample() + loc(1) + fn(1) + strings, False), (kind + sample(vals=b'\x05\x06') + loc(1) + fn(1) + strings, False),
        (kind + sample(locs=b'\x09') + loc(1) + fn(1) + strings, False),
        (kind + sample() + loc(1) + fn(1) + fn(1) + strings, False),
        (kind + sample(locs=b'\x00') + loc(0) + fn(1) + strings, False),
        (kind + sample() + loc(1, 0) + fn(1) + strings, False), (kind + sample() + loc(1) + fn(1, 99) + strings, False),
        # Broken gzip.
        (b'\x1f\x8b\x08\x00', False), (z[:-8] + b'\0\0\0\0' + z[-4:], False), (z + b'0123456789', False),
        (b'\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\xff\x01\x05\x00\x00\x00', False),
        # The formats before the protobuf. Those with nothing but addresses are accepted and leave nothing.
        (b'goroutine profile: total 3\n1 @ 0x1 0x2\n', True),
        (b'heap profile: 1: 2 [3: 4] @ heap/1048576\n1: 2 [3: 4] @ 0x1\n', True),
        (b'--- contention:\n1 1 @ 0x1\n', True),
        (b'--- Thread 1 (name: main/1) stack: ---\n  0x1\n--- Memory map: ---\n', True),
        (struct.pack('<5Q', 0, 3, 0, 10, 0), True),
        (struct.pack('<5Q', 0, 3, 1, 10, 0) + struct.pack('<2Q', 1, 1000), False),
        (b'--- heapz 1 ---\nformat = java\nresolution = bytes\n10 0 @ 0xa\n', False),
        (b'--- heapz 1 ---\nformat = java\nresolution = bytes\n1 99999999999999999999 @ 0xa\n', False),
        (b'--- heapz 1 ---\nformat = java\nresolution = bytes\n1 1 @ 0x11111111111111111111\n', False),
        (b'--- contentionz 1 ---\nformat = java\n1 2 @ 0xa\n', False),
    ]


class Profiles(unittest.TestCase):
    def test_formats(self):
        c = self.enterContext(fresh())
        c.register()
        for body, readable in uploads():
            with self.subTest(body=body[:40]):
                answer = c.call('POST', 'profiles/ingest?service=legacy', body, token=c.ingest,
                                status=200 if readable else 400, headers={'Content-Type':'application/octet-stream'})
                if readable:
                    self.assertEqual(answer, {})
                else:
                    self.assertTrue(answer['error'].startswith('profiling: parse pprof: '), answer)
        java = (b'--- heapz 1 ---\nformat = java\nresolution = bytes\n10 20 @ 0xa 0xb\n'
                b'0xa com.Foo.bar (Foo.java:3)\n0xb com.Main.main (Main.java:9)\n')
        c.call('POST', 'profiles/ingest?service=legacy', java, token=c.ingest,
               headers={'Content-Type':'application/octet-stream'})
        top = c.call('POST', 'profiles/top', {**WINDOW, 'fromDate': '2000-01-01T00:00:00Z', 'toDate': '2100-01-01T00:00:00Z',
                     'serviceName': 'legacy', 'type': 'inuse_space'}, scoped=True)
        self.assertEqual([(t['name'], t['flat'], t['cum']) for t in top],
                         [('com.Foo.bar', 10485765, 10485765), ('com.Main.main', 0, 10485765)])

    def test_wire_errors(self):
        """What is no protobuf or no gzip is refused, an unknown field is not."""
        c = self.enterContext(fresh())
        c.register()
        for path in ('otel/v1/traces', 'otel/v1/logs', 'otel/v1/metrics', 'otel/v1development/profiles'):
            for body, refused in [(b'\xff\xff', True), (b'\x0c', True), (b'\x0a\x05ab', True), (b'\x78\x05', False),
                                  (b'\x0a\x08\x0a\x06\x0a\x04\x0a\x02\xff\xfe', True)]:
                with self.subTest(path=path, body=body):
                    answer = c.call('POST', path, body, token=c.ingest, status=400 if refused else 200,
                                    headers={'Content-Type': 'application/x-protobuf'})
                    if refused:
                        self.assertRegex(answer['error'], '^Invalid OTLP: ')
        good = gzip.compress(b'{}')
        damaged = b'\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\xff\x07\x00'
        for path in ('otel/v1/traces', 'report', 'profiles/ingest'):
            for body in (b'', b'hello world!', good + b'0123456789', damaged, good[:-8] + b'\0\0\0\0' + good[-4:]):
                with self.subTest(path=path, body=body[:20]):
                    answer = c.call('POST', path, body, token=c.ingest, status=400, headers={'Content-Encoding': 'gzip'})
                    self.assertRegex(answer['error'], '^Invalid gzip: ')
        c.call('POST', 'otel/v1/traces', good + gzip.compress(b''), token=c.ingest, headers={'Content-Encoding': 'gzip'})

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

    def test_gauges(self):
        """A flame graph of a gauge adds up the last profile of each server."""
        c = self.enterContext(fresh())
        c.register()
        heap = pprof().replace(b'\x03cpu', b'\x0binuse_space')
        def at(body, seconds):
            return body.replace(field(9, AT*10**9), field(9, AT*10**9 + int(seconds*10**9)))
        for host, seconds in [('a', 0), ('b', 1), ('a', 2.5)]:
            c.call('POST', f'profiles/ingest?service=shop&serverName={host}', at(heap, seconds), token=c.ingest,
                   headers={'Content-Type':'application/octet-stream'})
        def read(path, **extra):
            return c.call('POST', 'profiles/'+path, {**WINDOW, **PAGE, 'serviceName':'shop', 'type':'inuse_space',
                          'isGauge':True, **extra}, scoped=True)
        self.assertEqual(read('flamegraph')['value'], 150)
        self.assertEqual(read('top')[0]['flat'], 150)
        self.assertEqual(read('flamegraph', serverName='a')['value'], 75)
        group, = read('grouped')['data']
        self.assertEqual((group['profileCount'], group['lastSeen']), (3, iso(AT + 2.5).replace('500000Z', '500Z')))

    def test_archive(self):
        """Every spelling Go's ParseBool takes for true keeps the uploads, and ages them out."""
        with tempfile.TemporaryDirectory() as root:
            old = Path(root)/'profiles'/'old.pprof'
            old.parent.mkdir()
            old.write_bytes(b'old')
            os.utime(old, (AT - 90*86400,)*2)
            c = self.enterContext(fresh(PROFILE_ARCHIVE_RAW='TRUE', STORAGE_PATH=root))
            c.register()
            c.call('POST', 'profiles/ingest?service=shop', pprof(), token=c.ingest,
                   headers={'Content-Type':'application/octet-stream'})
            for _ in range(100):
                kept = [p for p in Path(root).rglob('*.pprof') if p.stat().st_size]
                if kept and old not in kept:
                    break
                time.sleep(.1)
            self.assertEqual([p.read_bytes() for p in kept], [pprof()])

    def test_many_samples_of_few_stacks(self):
        """What a sample costs does not depend on how deep its stack is, as long as others have the same."""
        c = self.enterContext(fresh())
        c.register()
        names = [f'com.example.shop.checkout.OrderService$Lambda.process{i}' for i in range(500)]
        stacks = [dict(locationIndices=[1+(j*7+i) % 500 for i in range(40)]) for j in range(300)]
        def group(host):
            samples = [dict(stackIndex=1+i % 300, values=['5']) for i in range(6000)]
            return dict(resource=dict(attributes=[dict(key='service.name', value=dict(stringValue=host))]),
                        scopeProfiles=[dict(profiles=[dict(sampleType=dict(typeStrindex=1, unitStrindex=2),
                                                           timeUnixNano=str(AT*10**9), samples=samples)])])
        body = dict(dictionary=dict(stringTable=['', 'cpu', 'nanoseconds']+names,
                                    functionTable=[{}]+[dict(nameStrindex=3+i) for i in range(500)],
                                    locationTable=[{}]+[dict(lines=[dict(functionIndex=1+i)]) for i in range(500)],
                                    stackTable=[{}]+stacks),
                    resourceProfiles=[group(f'shop{i}') for i in range(4)])
        c.call('POST', 'otel/v1development/profiles', body, token=c.ingest)
        def read(path, **extra):
            return c.call('POST', 'profiles/'+path, {**WINDOW, **PAGE, 'serviceName':'shop3', 'type':'cpu',
                                                     'intervalMinutes':1, **extra}, scoped=True)
        self.assertEqual(read('flamegraph')['value'], 30000)
        self.assertEqual({row['flat'] for row in read('top')}, {100})
        self.assertEqual([point['value'] for point in read('series')], [30000])
        self.assertEqual([row['totalValue'] for row in read('grouped', search=' shop3 ')['data']], [30000])

    def test_types_without_a_sample_in_the_range(self):
        c = self.enterContext(fresh())
        c.register()
        body = pprof().replace(field(9, AT*10**9), field(9, (AT-86400)*10**9))
        c.call('POST', 'profiles/ingest?service=shop', body, token=c.ingest,
               headers={'Content-Type':'application/octet-stream'})
        query = dict(WINDOW, serviceName='shop')
        self.assertEqual([kind['type'] for kind in c.call('POST', 'profiles/types', query, scoped=True)], ['cpu'])


if __name__ == '__main__':
    unittest.main()
