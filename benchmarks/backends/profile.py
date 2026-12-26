#!/usr/bin/env python3
"""Profiles a Java server while the load runs, and says what its CPU time went to.

    ./profile.py java-tuned duckdb "ingest logs, 4096"
    ./profile.py --read results/new-profile-java-tuned-duckdb.txt

Needs async-profiler unpacked in jvm/async-profiler. The collapsed stacks stay in results/new-profile-*.txt."""
import collections
import re
import subprocess
import sys
import time

from pair import SETTINGS
from run import LOADGEN
from servers import HERE, Server, Slot, docker, variants

# A stack belongs to the first of ENGINES found anywhere in it, otherwise to the PART its deepest known frame is in.
ENGINES = [('SQLite', r'libsqlitejdbc'), ('DuckDB', r'duckdb::|duckdb_fsst|libfsst'),
           ('garbage collection', r'GenCollect|DefNew|Serial|G1|ParallelGC|PSParallel|VM_Gen|ParScav|GCTask|WeakProcessor'),
           ('JIT compiler', r'CompileBroker|C2Compiler|Compiler::compile|JVMCI|jdk/graal')]
PARTS = [('thread switching', r'futex|pthread_cond|LockSupport|unpark|ForkJoinPool\.(signal|awaitWork|deactivate|scan)|epoll_wait|VirtualThread\.'),
         ('sockets', r'SocketDispatcher|sun/nio/ch/(IOUtil|Net|EPoll)|ManagedSelector|SelectableChannelEndPoint\.(flush|fill)'),
         ('JSON', r'tools/jackson|fasterxml'),
         ('JDBC and row mapping', r'org/sqlite|org/duckdb|java/sql|InstrumentedDataSource|jdbc/core|hikari|RecordJdbc|postgresql'),
         ('sign-in and access', r'security|Jwt|SignedIn|interceptor'), ('protobuf and gzip', r'protobuf|Inflater|G[zZ][iI][pP]'),
         ('Spring', r'springframework'), ('Jetty', r'eclipse/jetty'), ('Traceway', r'tracewayapp')]


def part_of(frames):
    for name, pattern in ENGINES:
        if any(re.search(pattern, frame) for frame in frames):
            return name
    for frame in reversed(frames):
        for name, pattern in PARTS:
            if re.search(pattern, frame):
                return name
    return 'other'


def shares(path):
    samples = collections.Counter()
    for line in open(path):
        stack, count = line.rsplit(' ', 1)
        samples[part_of(stack.split(';'))] += int(count)
    for name, count in samples.most_common():
        print(f'{100 * count / samples.total():5.1f}% {name}')


def record(name, storage, phases):
    settings = dict(zip(SETTINGS.get(storage, [])[::2], SETTINGS.get(storage, [])[1::2]))
    env = dict([settings['--env'].split('=')]) if '--env' in settings else {}
    env['TRACEWAY_JAVA_OPTS'] = (variants().get(name, {}).get('java_opts', '-Xmx512m -XX:+UseSerialGC')
                                 + ' -XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints')
    slot, path = Slot(), HERE / f'results/new-profile-{name}-{storage}.txt'
    with Server(slot, storage, name, memory=settings.get('--mem', '1g'), env=env) as server:
        docker('cp', str(HERE / 'jvm/async-profiler'), f'{server.id}:/tmp/profiler')
        load = subprocess.Popen(['taskset', '-c', slot.load_cpus, LOADGEN, '--target', slot.address, '--warm', '15', '--seconds', '12',
                                 '--phases', phases], stderr=subprocess.PIPE, stdout=subprocess.DEVNULL, text=True)
        for line in load.stderr:
            if line.startswith('PHASE'):
                time.sleep(1)
                docker('exec', server.id, '/tmp/profiler/bin/asprof', '-d', '10', '-e', 'ctimer', '-i', '2ms', '-o', 'collapsed', '-f', '/tmp/stacks', '1')
                path.write_text(docker('exec', server.id, 'cat', '/tmp/stacks'))
        if load.wait():
            raise SystemExit('the load failed')
    return path


if __name__ == '__main__':
    if len(sys.argv) == 3 and sys.argv[1] == '--read':
        shares(sys.argv[2])
    elif len(sys.argv) == 4:
        shares(record(*sys.argv[1:]))
    else:
        raise SystemExit(__doc__)
