#!/usr/bin/env python3
"""What the endpoint list costs ClickHouse, in several forms of the same query: queries/endpoint_percentiles.py java

Loads the benchmark's rows through the server, takes the query it sent from ClickHouse's log, and runs each form with
eight connections in clickhouse-benchmark. "impact" is the score the list can be sorted by."""
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from run import LOADGEN
from servers import PASSWORD, Server, Slot, docker

THREE = re.compile(r'quantile\(0\.5\)\((\w+)\) AS p50_duration,\s*quantile\(0\.95\)\(\w+\) AS p95_duration,\s*quantile\(0\.99\)\(\w+\) AS p99_duration')


def fused(query):
    """Three quantile() calls as one quantiles(), which keeps one sample of the values instead of three."""
    changed = THREE.sub(r'quantiles(0.5, 0.95, 0.99)(\1) AS ps, ps[1] AS p50_duration, ps[2] AS p95_duration, ps[3] AS p99_duration', query)
    if changed == query:
        raise SystemExit('the query has no three quantile() calls: java-tuned and rust already differ')
    return changed


def forms(query):
    groups = query[query.index('FROM (') + 6:query.rindex(') ORDER BY')]
    order = query[query.rindex(') ORDER BY') + 1:]
    plain = f'SELECT *, total AS count FROM ({groups}){order}'
    return {'as the server sends it': query, 'without the impact formula': plain, 'one quantiles()': fused(query), 'both': fused(plain),
            'as sent, planned only': 'EXPLAIN PIPELINE ' + query, 'without the formula, planned only': 'EXPLAIN PIPELINE ' + plain}


def main():
    slot, name = Slot(), sys.argv[1] if len(sys.argv) > 1 else 'java'
    with Server(slot, 'pgch', name) as server:
        subprocess.run(['taskset', '-c', slot.load_cpus, LOADGEN, '--target', slot.address, '--warm', '6', '--seconds', '4',
                        '--phases', 'read endpoints'], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        server.clickhouse('SYSTEM FLUSH LOGS')
        query = server.clickhouse("SELECT query FROM system.query_log WHERE type = 'QueryFinish' AND query LIKE '%quantile(0.99)%'"
                                  " AND query NOT LIKE '%system.%' ORDER BY event_time DESC LIMIT 1 FORMAT TSVRaw")
        for form, text in forms(re.sub(r'\s*FORMAT \w+\s*$', '', query)).items():
            done = subprocess.run(['docker', 'exec', '-i', f'{slot.name}-ch', 'clickhouse-benchmark', '--password', PASSWORD, '--database', 'traceway',
                                   '-c', '8', '-t', '4', '--delay', '0'], input=text.replace('\n', ' ') + '\n', capture_output=True, text=True)
            rate = re.search(r'QPS: ([\d.]+)', done.stderr + done.stdout)
            print(f'{form:34} {rate.group(1) if rate else "failed"} queries per second')


if __name__ == '__main__':
    main()
