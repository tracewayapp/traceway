#!/usr/bin/env python3
"""Prints the tables of one or more result files: ./report.py results/2026-12-25-final.jsonl

Every number is the median of the undisturbed rounds, except p100, which is the slowest request of all of them."""
import json
import statistics
import sys
from collections import defaultdict

from run import disturbed


def number(value):
    return '-' if value is None else f'{value:,.0f}' if value >= 100 else f'{value:.1f}' if value >= 1 else f'{value:.3f}'


def summary(rows):
    """The numbers of one workload of one server over its undisturbed rounds, or None. Failed requests are of all rounds.
    A round without any answer is one whose server had been killed for memory: footprint() counts those."""
    good = [r for r in rows if not disturbed(r) and r['ok']]
    errors = sum(sum(r['errors'].values()) for r in rows if r['ok'])
    if not good:
        return None
    def middle(key):
        return statistics.median(r.get(key) or 0 for r in good)
    rates = sorted(r['reqPerSec'] for r in good)
    return dict(reqPerSec=middle('reqPerSec'), lowest=rates[0], highest=rates[-1], p50=middle('p50'), p95=middle('p95'), p99=middle('p99'),
                p100=max(r['p100'] for r in good), cores=middle('cores'),
                cpuMs=statistics.median(1000 * (r.get('cores') or 0) / r['reqPerSec'] for r in good),
                errors=errors, requests=sum(r['ok'] for r in rows), rounds=len(good), of=len(rows))


def footprint(rows):
    """Start and memory of a server over its rounds; a disturbance does not change them much."""
    rounds = list({r['round']: r for r in rows}.values())
    return {key: statistics.median(r[key] for r in rounds) for key in ('startSeconds', 'idleMiB', 'peakMiB')} | {
        'rounds': len(rounds), 'killedRounds': len({r['round'] for r in rows if r['oomKills'] > 0 or not r['ok']})}


def main():
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    rows = [json.loads(line) for path in sys.argv[1:] for line in open(path)]
    for row in rows:
        if 'failed' in row:
            print('FAILED', row['storage'], row['server'], row['round'], row['failed'][-200:])
    rows = [r for r in rows if 'failed' not in r]
    for storage in dict.fromkeys(r['storage'] for r in rows):
        of, servers = defaultdict(list), list(dict.fromkeys(r['server'] for r in rows if r['storage'] == storage))
        for r in rows:
            if r['storage'] == storage:
                of[r['phase'], r['server']].append(r)
        print(f'\n## {storage}\n\n| Workload | Server | Requests/s | lowest to highest | p50 | p95 | p99 | p100 ms | CPU ms/request | cores | failed | rounds |')
        print('| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |')
        for phase in dict.fromkeys(phase for phase, _ in of):
            for server in servers:
                s = summary(of[phase, server]) if of[phase, server] else None
                if s:
                    print(f'| {phase} | {server} |', ' | '.join([number(s['reqPerSec']), f"{number(s['lowest'])} to {number(s['highest'])}",
                          *(number(s[k]) for k in ('p50', 'p95', 'p99', 'p100', 'cpuMs')), f"{s['cores']:.2f}", str(s['errors']),
                          f"{s['rounds']} of {s['of']}"]), '|')
                elif of[phase, server]:
                    print(f'| {phase} | {server} | no undisturbed round |')
        print('\n| Server | Start | Idle | Peak | Rounds in which it was killed for memory |\n| --- | ---: | ---: | ---: | ---: |')
        for server in servers:
            f = footprint([r for r in rows if r['storage'] == storage and r['server'] == server])
            print(f"| {server} | {f['startSeconds']:.1f} s | {f['idleMiB']:.0f} MiB | {f['peakMiB']:.0f} MiB | {f['killedRounds']} of {f['rounds']} |")
    left_out = sum(map(disturbed, rows))
    print(f'\n{left_out} of {len(rows)} measurements were disturbed and are left out.')


if __name__ == '__main__':
    main()
