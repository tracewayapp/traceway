#!/usr/bin/env bash
# Build the released Go servers from the same commit, independent of the working tree.
set -euo pipefail
package=$(realpath "${1:?pass the unpacked directory produced by package.sh}")
cd "$(dirname "$0")/.."
release=b2523af92d9544df099f927cb9d736872229bed2 # backend/v2.0.19
tmp=$(realpath "$(mktemp -d)")
trap 'rm -rf -- "$tmp"' EXIT
git -C .. archive "$release" backend cli | tar -xf - -C "$tmp"
unset TEST_DATABASES
export TEST_OLD_SCHEMA=1 GO_SERVER="$tmp/go-server"
for kind in sqlite duckdb pgch; do
    export SERVER="$package/traceway-server-$kind"
    echo "Upgrading backend/v2.0.19 with $kind"
    case "$kind" in
        sqlite) tags='' ;;
        duckdb) tags=telemetry_duckdb ;;
        pgch) tags='transactional_pg telemetry_ch' ;;
    esac
    (cd "$tmp/backend" && go build -tags "$tags" -o "$GO_SERVER" ./cmd/traceway)
    if [[ $kind == pgch ]]; then
        python3 tests/storage.py case upgrade.Upgrade
    else
        python3 tests/upgrade.py
    fi
done
