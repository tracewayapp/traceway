#!/usr/bin/env python3
"""Turns the raw rows of results/*.jsonl into the numbers of a report: ./summary.py > summary.json

workloads  one row per result file, storage, server and workload: medians of the undisturbed rounds (see report.py)
servers    their start and memory
pairs      the runs of pair.py: how a variant did against the one that ran beside it, in the same minute
versions   which commit a server name stands for (versions.json)
experiments  what was tried (experiments.json) with its numbers looked up in the rows above
profiles   what the CPU time of the Java server went to, from profile.py"""
import json
import statistics
from collections import defaultdict
from pathlib import Path

from report import footprint, summary
from servers import HERE

WORKLOADS = {'fixed 30 requests per second': 'Steady load', 'fixed 60 requests per second': 'Steady load',
             'read projects list': 'Project list', 'read logs, latest 50': 'Latest 50 logs',
             'read endpoints, p50 to p99': 'Endpoint percentiles', 'read metric chart': 'Metric chart',
             'ingest logs, 100 per request': 'Upload 100 logs', 'ingest spans, 100 per request': 'Upload 100 spans',
             'ingest metrics, 100 per request': 'Upload 100 metrics', 'ingest logs, 4096 per request': 'Upload 4,096 logs'}


def rounded(values):
    return {key: float(f'{v:.4g}') if isinstance(v, float) else v for key, v in values.items()}


def pairs(rows):
    """Disturbances hit both sides of a pair alike, so no round is left out."""
    sides = defaultdict(dict)
    for row in rows:
        sides[row['storage'], row['pair'], row['phase'], row['round']][row['server'] == row['pair']] = row
    rounds = defaultdict(list)
    for (storage, variant, phase, _), both in sides.items():
        if len(both) == 2:
            rounds[storage, variant, both[False]['server'], phase].append((both[False], both[True]))
    for (storage, variant, base, phase), found in rounds.items():
        def middle(of):
            return statistics.median(of(old) for old, _ in found), statistics.median(of(new) for _, new in found)
        ratios = [new['reqPerSec'] / old['reqPerSec'] for old, new in found]
        about = {'storage': storage, 'variant': variant, 'base': base, 'workload': WORKLOADS[phase], 'gain': statistics.median(ratios),
                 'lowest': min(ratios), 'highest': max(ratios), 'rounds': len(ratios)}
        for name, of in {'reqPerSec': lambda r: r['reqPerSec'], 'cpuMs': lambda r: 1000 * r['cores'] / r['reqPerSec'],
                         'idleMiB': lambda r: r['idleMiB'], 'peakMiB': lambda r: r['peakMiB'], 'p99': lambda r: r['p99']}.items():
            about[name + 'Before'], about[name] = middle(of)
        yield rounded(about)


def looked_up(experiment, workloads, servers, compared):
    """Before and after of an experiment, from the rows it names. A probe brings its own numbers."""
    def found(rows, **keys):
        return next(r for r in rows if all(r[key] == value for key, value in keys.items()))
    if 'pair' in experiment:
        storage, variant, base, workload = experiment['pair']
        p = found(compared, storage=storage, variant=variant, base=base, workload=workload)
        return {'storage': storage, 'workload': workload, 'unit': 'requests/s', 'before': p['reqPerSecBefore'], 'after': p['reqPerSec'],
                'gain': p['gain'], 'cpuBefore': p['cpuMsBefore'], 'cpuAfter': p['cpuMs'], 'peakBefore': p['peakMiBBefore'],
                'peakAfter': p['peakMiB'], 'idleBefore': p['idleMiBBefore'], 'idleAfter': p['idleMiB'], 'rounds': p['rounds'], 'by': 'side by side'}
    if 'compare' in experiment:
        c = experiment['compare']
        measure, sides = c.get('measure', 'reqPerSec'), []
        for run, server in (c['from'], c['to']):
            where = dict(run=run, server=server, storage=c['storage'])
            sides.append(found(servers, **where) | (found(workloads, **where, workload=c['workload']) if 'workload' in c else {}))
        old, new = sides
        return {'storage': c['storage'], 'workload': c.get('workload', 'All workloads'),
                'unit': {'reqPerSec': 'requests/s', 'p100': 'ms, slowest request', 'peakMiB': 'MiB, peak memory'}[measure],
                'before': old[measure], 'after': new[measure], 'gain': new[measure] / old[measure], 'cpuBefore': old.get('cpuMs'),
                'cpuAfter': new.get('cpuMs'), 'peakBefore': old['peakMiB'], 'peakAfter': new['peakMiB'], 'idleBefore': old['idleMiB'],
                'idleAfter': new['idleMiB'], 'rounds': min(old['rounds'], new['rounds']),
                'by': 'same session' if c['from'][0] == c['to'][0] else 'two sessions'}
    p = experiment.get('probe')
    return {**p, 'workload': p['what'], 'gain': p['after'] / p['before'] if p['before'] else None} if p else {}


def main():
    workloads, servers, compared = [], [], []
    for path in sorted(Path(HERE, 'results').glob('2*.jsonl')):
        rows = [row for row in map(json.loads, open(path)) if 'failed' not in row]
        compared += pairs([row for row in rows if 'pair' in row])
        groups, by_server = defaultdict(list), defaultdict(list)
        for row in rows:
            if 'pair' not in row:
                where = path.stem, row['storage'], row['server'], row['mem'], row.get('env', '')
                groups[where, row['phase']].append(row)
                by_server[where].append(row)
        def about(where):
            return dict(zip(('run', 'storage', 'server', 'memory', 'env'), where))
        for (where, phase), rows in groups.items():
            found = summary(rows)
            workloads.append(about(where) | {'workload': WORKLOADS[phase]} | (rounded(found) if found else {'rounds': 0, 'of': len(rows)}))
        servers += [about(where) | rounded(footprint(rows)) for where, rows in by_server.items()]
    experiments = [{key: e.get(key) for key in ('id', 'language', 'area', 'title', 'why', 'commit', 'patch', 'outcome', 'unmeasured')}
                   | rounded(looked_up(e, workloads, servers, compared)) for e in json.loads(Path(HERE, 'experiments.json').read_text())]
    print(json.dumps({'versions': json.loads(Path(HERE, 'versions.json').read_text()), 'workloads': workloads, 'servers': servers,
                      'pairs': compared, 'experiments': experiments,
                      'profiles': json.loads(Path(HERE, 'results/2026-12-25-java-profiles.json').read_text())}))


if __name__ == '__main__':
    main()
