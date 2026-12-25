#!/usr/bin/env bash
# Builds the Java server (unit tests included) and runs harness suites from
# backend-rust/tests against it, one at a time.
#
#   ./check.sh                      the foundation suites (see SUITES below)
#   ./check.sh accounts tokens      chosen suites (file names without .py)
#   ./check.sh contract.Contract.test_login
#   STORAGE=pgch ./check.sh accounts.Accounts.test_project   on disposable PostgreSQL + ClickHouse
#   STORAGE=duckdb ./check.sh accounts                       DuckDB telemetry
#   SKIP_BUILD=1 ./check.sh ...     reuse the last build
#
# A suite on pgch runs one test case per database pair (tests/storage.py case),
# so name single tests there.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
tests="$here/../backend-rust/tests"
export MAVEN_OPTS=${MAVEN_OPTS:--Xmx1g}

SUITES=(accounts tokens members middleware request_limits frontend origin contract startup)

if [[ -z ${SKIP_BUILD:-} ]]; then
    (cd "$here" && mise exec -- mvn -q package) || exit 1
fi

case ${STORAGE:-sqlite} in
    sqlite) server="$here/bin/traceway-java" ;;
    duckdb) server="$here/bin/traceway-java-duckdb"; export TEST_TELEMETRY=duckdb ;;
    pgch) server="$here/bin/traceway-java-pgch" ;;
    *) echo "STORAGE must be sqlite, duckdb or pgch" >&2; exit 2 ;;
esac

if [[ $# -gt 0 ]]; then
    SUITES=("$@")
fi

failed=()
for suite in "${SUITES[@]}"; do
    echo "== $suite"
    module=${suite%%.*}
    rest=${suite#"$module"}
    rest=${rest#.}
    if [[ ${STORAGE:-sqlite} == pgch ]]; then
        (cd "$tests/.." && SERVER="$server" python3 tests/storage.py case "$suite") || failed+=("$suite")
    elif [[ -n $rest ]]; then
        (cd "$tests" && SERVER="$server" python3 "$module.py" "$rest") || failed+=("$suite")
    else
        (cd "$tests" && SERVER="$server" python3 "$module.py") || failed+=("$suite")
    fi
done

if [[ ${#failed[@]} -gt 0 ]]; then
    echo "FAILED: ${failed[*]}"
    exit 1
fi
echo "OK: ${SUITES[*]}"
