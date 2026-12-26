#!/usr/bin/env python3
"""Compares variants with the first one, two at a time on half of the machine each, so both have the same disturbances.

    ./pair.py --storage duckdb --phases "ingest logs, 4096" --servers java-tuned,java-tuned-serial --out results/today.jsonl

Sides are swapped every round. A variant's gain is the median of its ratio to the first one over the rounds."""
import argparse
import json
import statistics
import subprocess
import sys
import tempfile
from collections import defaultdict
from pathlib import Path

from servers import HERE

SETTINGS = {'sqlite': ['--env', 'SQLITE_CACHE_SIZE_MB=32'], 'duckdb': ['--mem', '2g', '--env', 'DUCKDB_MEMORY_LIMIT=1GB']}


def options():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('--servers', required=True)
    p.add_argument('--storage', choices=['sqlite', 'duckdb'], required=True, help='the databases of pgch need the other CPUs')
    p.add_argument('--phases', required=True)
    p.add_argument('--rounds', type=int, default=3)
    p.add_argument('--warm', default='10', help='seconds; GraalVM needed 45')
    p.add_argument('--seconds', default='8')
    p.add_argument('--out', default='results/new-pairs.jsonl')
    return p.parse_args()


def side(o, slot, name, out):
    return subprocess.Popen([sys.executable, HERE / 'run.py', '--slot', str(slot), '--anyway', '--rounds', '1', '--servers', name,
                             '--storages', o.storage, '--warm', o.warm, '--seconds', o.seconds, '--phases', o.phases, '--out', out,
                             *SETTINGS[o.storage]], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


def compare(o, base, other, number):
    """One round of a pair: the rows of both by (workload, server)."""
    rows = {}
    with tempfile.TemporaryDirectory() as folder:
        sides = []
        for slot, name in enumerate((base, other) if number % 2 else (other, base)):
            out = Path(folder, f'{slot}.jsonl')
            sides.append((name, out, side(o, slot, name, out)))
        for name, out, process in sides:
            said = process.communicate()[0]
            if process.returncode or not out.exists():
                print(name, 'failed:', said[-700:], flush=True)
                continue
            for row in map(json.loads, out.read_text().splitlines()):
                if 'failed' in row:
                    print(name, 'failed:', row['failed'][-200:], flush=True)
                    continue
                rows[row['phase'], name] = row | {'pair': other, 'round': number}
    return rows


def main():
    o = options()
    base, *others = o.servers.split(',')
    gains, rows_of = defaultdict(list), defaultdict(list)
    for number in range(1, o.rounds + 1):
        for other in others:
            rows = compare(o, base, other, number)
            with open(o.out, 'a') as file:
                file.writelines(json.dumps(row) + '\n' for row in rows.values())
            for (phase, name), row in rows.items():
                rows_of[phase, other, name].append(row)
                if name == other and (phase, base) in rows:
                    gains[phase, other].append(row['reqPerSec'] / rows[phase, base]['reqPerSec'])
    for (phase, other), ratios in gains.items():
        def middle(name, of):
            return statistics.median(map(of, rows_of[phase, other, name]))
        def cpu(row):
            return 1000 * row['cores'] / row['reqPerSec']
        print(f'{phase}: {other} is {statistics.median(ratios):.2f}x {base} ({" ".join(f"{r:.2f}" for r in ratios)}),'
              f' CPU {middle(other, cpu):.2f} against {middle(base, cpu):.2f} ms per request,'
              f' peak {middle(other, lambda r: r["peakMiB"]):.0f} against {middle(base, lambda r: r["peakMiB"]):.0f} MiB')


if __name__ == '__main__':
    main()
