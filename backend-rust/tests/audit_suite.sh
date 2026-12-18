#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
reference=$(realpath "$1")
release=$(cargo metadata --no-deps --format-version 1 --locked | python3 -c 'import json,sys; print(json.load(sys.stdin)["target_directory"])')/release
kind=$2
export SERVER="$reference/$kind-server" TEST_EVIDENCE_FILE="$reference/$kind.evidence"
: >"$TEST_EVIDENCE_FILE"
: >"$reference/$kind.sql"
if [[ $kind == rust ]]; then export TEST_COMMIT_RECOVERY=1; else unset TEST_COMMIT_RECOVERY; fi
source tests/suite.sh
if [[ $kind == go ]]; then
    export SERVER="$reference/loki/go-server"
    : >"$reference/loki/go.sql"
fi
LOKI=1 python3 tests/middleware.py
python3 tests/queries.py Queries.test_logql Queries.test_logql_pipelines
python3 tests/pipelines.py
python3 tests/log_templates.py
python3 tests/loki_fields.py
