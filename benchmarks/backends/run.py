#!/usr/bin/env python3
"""Measures Traceway servers one after the other in capped containers. README.md says how and why.

    ./run.py --servers go,rust,java --storages sqlite --env SQLITE_CACHE_SIZE_MB=32 --out results/today.jsonl
"""
import argparse
import json
import subprocess
import threading
import time
from pathlib import Path

import machine
from servers import HERE, Server, Slot

LOADGEN = HERE / 'loadgen/loadgen'
# A row is left out of the results when other programs used more than this while it was measured.
OTHER_CORES, SWAPPED_PAGES = 2, 2000


def options():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('--servers', default='go,java', help='image names or variants of variants.json')
    p.add_argument('--storages', default='sqlite,duckdb,pgch')
    p.add_argument('--rounds', type=int, default=3)
    p.add_argument('--cpus', default='2')
    p.add_argument('--mem', default='1g', help='memory of the server, without swap')
    p.add_argument('--env', default='', help='A=1,B=2 for the servers')
    p.add_argument('--seconds', default='10', help='length of a workload')
    p.add_argument('--rate', default='60', help='requests per second of the fixed-rate workload')
    p.add_argument('--phases', default='', help='workloads to run, as parts of their names separated by |')
    p.add_argument('--warm', default='', help='warm up only the workloads that are measured, for this many seconds each')
    p.add_argument('--out', default='results/new.jsonl')
    p.add_argument('--slot', type=int, help='0 or 1: half of the machine, for pair.py')
    p.add_argument('--anyway', action='store_true', help='do not wait for a quiet machine')
    return p.parse_args()


def disturbed(row):
    return (row.get('otherCores') or 0) > OTHER_CORES or (row.get('swappedPages') or 0) > SWAPPED_PAGES


class Watch(threading.Thread):
    """Samples the counters five times a second while the load runs."""

    def __init__(self, server, load):
        super().__init__(daemon=True)
        self.load, self.samples, self.done = load, [], threading.Event()
        self.app = machine.Container(server.id, machine.root_disk())
        self.databases = [machine.Container(i) for i in server.databases]

    def run(self):
        while not self.done.wait(.2):
            if machine.free_disk_mib() < 900:
                self.load.kill()
                print('stopped: the disk is almost full', flush=True)
                return
            try:
                self.samples.append(self._sample())
            except (OSError, StopIteration):
                pass  # a container or the load generator has just ended

    def _sample(self):
        own = self.app.cpu_ms()
        writes, written = self.app.disk_writes()
        return dict(ms=time.time() * 1000, memory=self.app.memory_mib(), cpu=own, machine=machine.cpu_ms(),
                    benchmark=own + sum(d.cpu_ms() for d in self.databases) + machine.process_cpu_ms(self.load.pid),
                    writes=writes, written=written, swapped=machine.swapped_pages())

    def usage(self, start, seconds):
        """What was used during a workload."""
        during = [s for s in self.samples if start <= s['ms'] <= start + seconds * 1000]
        if len(during) < 2:
            return {}
        a, b = during[0], during[-1]
        grew = {key: b[key] - a[key] for key in a}
        return dict(cores=round(grew['cpu'] / grew['ms'], 2), otherCores=round((grew['machine'] - grew['benchmark']) / grew['ms'], 2),
                    writes=grew['writes'], writtenKiB=grew['written'] // 1024, swappedPages=grew['swapped'])


def measure(o, slot, storage, name, number):
    if not o.anyway:
        machine.wait_until_quiet()
    if machine.free_disk_mib() < 2000:
        raise SystemExit(f'only {machine.free_disk_mib()} MiB of disk left')
    env = dict(pair.split('=', 1) for pair in o.env.split(',') if pair)
    began = time.time()
    with Server(slot, storage, name, o.cpus, o.mem, env) as server:
        command = ['taskset', '-c', slot.load_cpus, str(LOADGEN), '--target', slot.address, '--seconds', o.seconds, '--rate', o.rate]
        command += ['--warm', o.warm] if o.warm else []
        command += ['--phases', o.phases] if o.phases else []
        idle = machine.Container(server.id).memory_mib()
        load = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        watch = Watch(server, load)
        watch.start()
        out, problems = load.communicate()
        watch.done.set()
        watch.join()
        about = dict(storage=storage, server=name, round=number, cpus=o.cpus, mem=o.mem, env=o.env,
                     startSeconds=round(server.start_seconds, 2), idleMiB=round(idle),
                     peakMiB=round(max(s['memory'] for s in watch.samples)), oomKills=watch.app.oom_kills())
        rows = [about | row | watch.usage(row['startedUnixMs'], row['seconds']) for row in map(json.loads, out.splitlines())]
        if load.returncode:
            rows.append(about | {'failed': problems[-400:]})
        if any(row.get('errors') for row in rows):
            Path(o.out).with_name(f'log-{name}-{storage}-{int(began)}.txt').write_text(server.log())
    with open(o.out, 'a') as file:
        file.writelines(json.dumps(row) + '\n' for row in rows)
    print(storage, name, number, f'start {about["startSeconds"]:.1f} s, idle {about["idleMiB"]} MiB, peak {about["peakMiB"]} MiB,'
          f' killed for memory {about["oomKills"]}, {time.time() - began:.0f} s' + (', FAILED' if load.returncode else ''), flush=True)


def finished(path):
    """Rounds that are in the file already and were not disturbed, so a run that was stopped goes on where it was."""
    rounds = {}
    if Path(path).exists():
        for row in map(json.loads, open(path)):
            rounds.setdefault((row['storage'], row['server'], row['round']), []).append(disturbed(row))
    return {key for key, bad in rounds.items() if sum(bad) < 3}


def main():
    o = options()
    if not LOADGEN.exists():
        raise SystemExit('build the load generator first: cd loadgen && go build -o loadgen .')
    slot, done, servers = Slot(o.slot, int(o.cpus)), finished(o.out), o.servers.split(',')
    for number in range(1, o.rounds + 1):
        for storage in o.storages.split(','):
            for name in servers if number % 2 else servers[::-1]:
                if (storage, name, number) not in done:
                    measure(o, slot, storage, name, number)


if __name__ == '__main__':
    main()
