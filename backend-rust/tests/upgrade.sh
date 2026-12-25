#!/usr/bin/env bash
# Test one CI build or every storage variant in an unpacked release package.
set -euo pipefail
package=$(realpath "${1:?pass the unpacked package directory, or a server binary and its storage kind}")
kinds=(sqlite duckdb pgch)
case "${2:-}" in
    sqlite|duckdb|pgch) kinds=("$2") ;;
    '') ;;
    *) echo "Expected sqlite, duckdb or pgch" >&2; exit 1 ;;
esac
cd "$(dirname "$0")/.."
tmp=$(realpath "$(mktemp -d)")
trap 'rm -rf -- "$tmp"' EXIT
unset TEST_DATABASES
export GO_SERVER="$tmp/go-server" GO_FALLBACK="$tmp/go-fallback"
if [[ " ${kinds[*]} " == *" pgch "* ]]; then
    (cd ../backend && go build -tags 'transactional_pg telemetry_ch' -o "$GO_FALLBACK" ./cmd/traceway)
fi
for release in b2523af92d9544df099f927cb9d736872229bed2 8703b7538323bb12fbecf2cc7be2fe167681bf10; do
    if [[ "${GITHUB_ACTIONS:-}" == true ]] && ! git -C .. cat-file -e "$release^{commit}" 2>/dev/null; then
        git -C .. fetch --no-tags --depth=1 origin "$release"
    fi
    mkdir "$tmp/$release"
    git -C .. archive "$release" backend cli | tar -xf - -C "$tmp/$release"
    case "$release" in
        b2523af*) export TEST_OLD_SCHEMA=1 ;; # backend/v2.0.19
        8703b75*) export TEST_OLD_SCHEMA=0 ;; # backend/v2.1.21
    esac
    for kind in "${kinds[@]}"; do
        export SERVER="$package/traceway-server-$kind"
        if [[ -n "${2:-}" ]]; then SERVER="$package"; fi
        echo "Upgrading and rolling back $release with $kind"
        case "$kind" in
            sqlite) tags='' ;;
            duckdb) tags=telemetry_duckdb ;;
            pgch) tags='transactional_pg telemetry_ch' ;;
        esac
        (cd "$tmp/$release/backend" && go build -tags "$tags" -o "$GO_SERVER" ./cmd/traceway)
        if [[ $kind == pgch ]]; then
            python3 tests/storage.py case upgrade.Upgrade
        else
            python3 tests/upgrade.py
        fi
    done
done
