#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${SERVER:?provide a server built for DuckDB}"
for suite in contract traces issues archive symbols monitors; do
    python3 "tests/$suite.py"
done
python3 tests/queries.py Queries.test_promql
python3 tests/native.py --bench
