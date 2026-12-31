"""Audit a single batch retry per explicitly refused request at reduced concurrency."""
from argparse import ArgumentParser
from collections import Counter
from contextlib import nullcontext
import json
import os
from pathlib import Path
import secrets
import tempfile
import time

from load import audit, logs, serve, verify, wave
from storage import databases


def run(args, settings):
    template = json.dumps(logs(args.batch), separators=(",", ":")).encode()
    batches = range(args.requests)
    with tempfile.TemporaryDirectory() as d:
        with serve(os.environ["SERVER"], Path(d), secrets.token_hex(32), settings=settings) as c:
            c.register()
            c.conn.close()
            c.conn.timeout = 90
            start = time.monotonic()
            outcomes, initial = wave(c, args.clients, batches, template)
            accepted = {k for k, status, _, _ in outcomes if status == "200"}
            pending = {k: int(hint) for k, status, _, hint in outcomes if status == "503"
                       and hint and hint.isdecimal() and 0 < int(hint) <= 60}
            report = dict(clients=args.clients, requests=args.requests, batch=args.batch,
                          initial=Counter(r[1] for r in outcomes), seconds=round(initial, 3))
            if pending:
                report["wait"] = max(pending.values())
                time.sleep(report["wait"])
                retries, duration = wave(c, min(len(pending), args.retry_clients), sorted(pending), template)
                report.update(retries=Counter(r[1] for r in retries), retry_seconds=round(duration, 3))
                accepted.update(k for k, status, _, _ in retries if status == "200")
            report.update(total_seconds=round(time.monotonic()-start, 3))
            report.update(verify(c, accepted, args.batch))
        report["audit"] = audit(Path(d), settings, accepted, args.batch)
        print(json.dumps(report), flush=True)
        if (accepted != set(batches) or report["observed"] != report["expected"]
                or report.get("bad_batches") or any((report["audit"] or {}).values())):
            raise SystemExit("Some batches were lost, duplicated, refused, or left unconfirmed")


if __name__ == "__main__":
    parser = ArgumentParser()
    parser.add_argument("--clients", type=int, default=128)
    parser.add_argument("--requests", type=int, default=256)
    parser.add_argument("--batch", type=int, default=512)
    parser.add_argument("--retry-clients", type=int, default=8)
    parser.add_argument("--slots", type=int, help="Override the initial server admission limit and disable waiting")
    parser.add_argument("--pgch", action="store_true")
    args = parser.parse_args()
    if not (1 <= args.clients <= args.requests and args.batch > 0 and args.retry_clients > 0):
        parser.error("Provide positive sizes and enough requests for all clients")
    with databases() if args.pgch else nullcontext({}) as settings:
        if args.slots:
            settings.update(INGEST_MAX_CONCURRENT=str(args.slots), INGEST_ADMISSION_WAIT_SECONDS="0")
        run(args, settings)
