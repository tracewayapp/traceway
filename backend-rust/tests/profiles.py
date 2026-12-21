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


def malformed():
    """Bodies google/pprof's Parse rejects or reads in a legacy format, with Go's answer."""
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
    parse, bad = 'parsing profile: ', 'malformed profile: '
    return [
        (b'', parse + 'empty input file'), (b'bad', parse + 'unrecognized profile format'),
        (good + field(9, 5) + field(9, 6), parse + 'concatenated profiles detected'),
        (good + b'\xff' * 11, parse + 'unrecognized profile format'),
        (fn(1) + field(6, b'x'), parse + 'unrecognized profile format'),
        (sample() + loc(1) + fn(1) + strings, bad + 'missing sample type information'),
        (kind + sample(vals=b'\x05\x06') + loc(1) + fn(1) + strings, bad + 'mismatch: sample has 2 values vs. 1 types'),
        (kind + sample(locs=b'\x09') + loc(1) + fn(1) + strings, bad + 'sample has nil location'),
        (good + field(3, field(1, 4)) + field(3, field(1, 4)), bad + 'multiple mappings with same id: 4'),
        (kind + sample() + loc(1) + fn(1) + fn(1) + strings, bad + 'multiple functions with same id: 1'),
        (kind + sample(locs=b'\x00') + loc(0) + fn(1) + strings, bad + 'found location with reserved id=0'),
        (kind + sample() + loc(1, 0) + fn(1) + strings, bad + 'location id: 1 has a line with nil function'),
        (kind + sample() + loc(1) + fn(1, 99) + strings, parse + 'unrecognized profile format'),
        (good + field(99, 5), None), (z + gzip.compress(b''), None), (b'\x1f\x8b\x08\x00', 'decompressing profile: unexpected EOF'),
        (z[:-8] + b'\0\0\0\0' + z[-4:], 'decompressing profile: gzip: invalid checksum'),
        (z + b'0123456789', 'decompressing profile: gzip: invalid header'),
        (b'\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\xff\x01\x05\x00\x00\x00', 'decompressing profile: flate: corrupt input before offset 5'),
        (b'\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\xff\x05\xff\xff\xff\xff', 'decompressing profile: flate: corrupt input before offset 3'),
        (b'goroutine profile: total 3\n1 @ 0x1 0x2\n', None),
        (b'goroutine profile: total 3\n09 @ 0x1\n', parse + 'malformed profile format'),
        (b'heap profile: 1: 2 [3: 4] @ heap/1048576\n0: 2 [3: 4] @ 0x1\n', parse + 'inuse count was 0 but inuse bytes was 2'),
        (b'heap profile: 1: 2 [3: 4] @ heap/1048576\nzzz\n', parse + 'unexpected number of sample values: got 0, want 6'),
        (b'heap profile: 1: 2 [3: 4] @ heap/1048576\n1: 2 [3: 4] @ 0x11111111111111111111\n',
         parse + 'malformed sample: 1: 2 [3: 4] @ 0x11111111111111111111: failed to parse as hex 64-bit number: 0x11111111111111111111'),
        (b'--- contention:\n99999999999999999999 1 @ 0x1\n', parse + 'malformed sample: 99999999999999999999 1 @ 0x1: '
         'strconv.ParseInt: parsing "99999999999999999999": value out of range'),
        (b'--- Thread 1 (name: main/1) stack: ---\n  0x1\n--- Memory map: ---\n', None),
        (b'--- heapz 1 ---\nformat = java\nresolution = bytes\n10 0 @ 0xa\n', parse + 'parsing sample 10 0 @ 0xa: second value must be non-zero'),
        (b'--- contentionz 1 ---\nformat = java\n1 2 @ 0xa\n', parse + 'missing sample type information'),
        (b'--- heapz 1 ---\nformat = java\nresolution = bytes\n09 1 @ 0xa\n', parse + 'parsing sample 09 1 @ 0xa: strconv.ParseInt: parsing "09": invalid syntax'),
        (struct.pack('<5Q', 0, 3, 0, 10, 0) + struct.pack('<2Q', 1, 1000), parse + 'unrecognized profile format'),
        (b'x' * 70000, parse + 'bufio.Scanner: token too long'),
    ]


class Profiles(unittest.TestCase):
    def test_malformed(self):
        c = self.enterContext(fresh())
        c.register()
        for body, error in malformed():
            with self.subTest(body=body[:40]):
                answer = c.call('POST', 'profiles/ingest?service=legacy', body, token=c.ingest,
                                status=400 if error else 200, headers={'Content-Type':'application/octet-stream'})
                self.assertEqual(answer, {'error': 'profiling: parse pprof: ' + error} if error else {})
        java = (b'--- heapz 1 ---\nformat = java\nresolution = bytes\n10 20 @ 0xa 0xb\n'
                b'0xa com.Foo.bar (Foo.java:3)\n0xb com.Main.main (Main.java:9)\n')
        c.call('POST', 'profiles/ingest?service=legacy', java, token=c.ingest,
               headers={'Content-Type':'application/octet-stream'})
        top = c.call('POST', 'profiles/top', {**WINDOW, 'fromDate': '2000-01-01T00:00:00Z', 'toDate': '2100-01-01T00:00:00Z',
                     'serviceName': 'legacy', 'type': 'inuse_space'}, scoped=True)
        self.assertEqual([(t['name'], t['flat'], t['cum']) for t in top],
                         [('com.Foo.bar', 10485765, 10485765), ('com.Main.main', 0, 10485765)])

    def test_wire_errors(self):
        """OTLP protobuf bodies are read as protobuf-go reads them."""
        c = self.enterContext(fresh())
        c.register()
        # protobuf-go picks this space at random for each build, so nobody relies on its texts.
        decode = 'proto: cannot parse invalid wire-format data'
        utf8 = 'string field contains invalid UTF-8'
        for path, prefix in [('otel/v1/traces', 'failed to unmarshal protobuf: '), ('otel/v1/logs', 'failed to unmarshal protobuf: '),
                             ('otel/v1/metrics', 'failed to unmarshal protobuf: '),
                             ('otel/v1development/profiles', 'profiling: unmarshal otlp profiles: ')]:
            for body, error in [(b'\xff\xff', decode), (b'\x0c', decode), (b'\x0a\x05ab', decode), (b'\x08\x05', None),
                                (b'\x0b\x10\x01\x0c', None), (b'\x0a\x08\x0a\x06\x0a\x04\x0a\x02\xff\xfe', utf8)]:
                with self.subTest(path=path, body=body):
                    answer = c.call('POST', path, body, token=c.ingest, status=400 if error else 200,
                                    headers={'Content-Type': 'application/x-protobuf'})
                    if error:
                        self.assertEqual(answer['error'].replace('\u00a0', ' '), prefix + error)
        good = gzip.compress(b'{"resourceSpans":[]}')
        corrupt = b'\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\xff\x07\x00'
        for path, cases in [
            ('otel/v1/traces', [(b'', 'failed to create gzip reader: EOF'), (b'hello world!', 'failed to create gzip reader: gzip: invalid header'),
                                (good + b'0123456789', 'gzip: invalid header'), (corrupt, 'flate: corrupt input before offset 1'),
                                (good[:-8] + b'\0\0\0\0' + good[-4:], 'gzip: invalid checksum'), (good + gzip.compress(b''), None)]),
            ('report', [(b'hello world!', 'Invalid gzip'), (corrupt, 'flate: corrupt input before offset 1')]),
            ('profiles/ingest', [(b'\x1f', 'Invalid gzip'), (corrupt, 'failed to read request body')]),
        ]:
            for body, error in cases:
                with self.subTest(path=path, body=body[:20]):
                    answer = c.call('POST', path, body, token=c.ingest, status=400 if error else 200,
                                    headers={'Content-Encoding': 'gzip'})
                    if error:
                        self.assertEqual(answer, {'error': error})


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
        self.assertEqual((group['profileCount'], group['lastSeen']), (3, iso(AT + 2.5).replace('500000Z', '5Z')))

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


if __name__ == '__main__':
    unittest.main()
