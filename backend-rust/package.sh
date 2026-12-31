#!/usr/bin/env bash
# Build the three standalone servers and keep a distinct binary for each test run.
set -euo pipefail
cd "$(dirname "$0")"
target=$(cargo metadata --no-deps --format-version 1 --locked | python3 -c 'import json,sys; print(json.load(sys.stdin)["target_directory"])')
dest=${1:-"$target/packages"}
mkdir -p "$dest"
temp=$(mktemp -d "$dest/.build.XXXXXXXX")
trap 'rm -rf -- "$temp"' EXIT
revision=$(git rev-parse --short=12 HEAD)
suffix="$(uname -s)-$(uname -m)"
# Optimized as one program, which takes minutes and is only worth it for what is shipped.
export CARGO_PROFILE_RELEASE_LTO=fat CARGO_PROFILE_RELEASE_CODEGEN_UNITS=1
for feature in pgch duckdb sqlite; do
    flags=(--features "$feature" -p traceway-rust)
    if [[ $feature == sqlite ]]; then
        flags=(--workspace)
    fi
    cargo build --locked --release "${flags[@]}"
    install -m755 "$target/release/traceway-rust" "$temp/traceway-server-$feature"
done
for binary in traceway traceway-write traceway-runner; do
    install -m755 "$target/release/$binary" "$temp/$binary"
done
for cli in traceway traceway-write; do
    "$temp/$cli" --help >/dev/null
done
cp ../LICENSE "$temp/"
git rev-parse HEAD >"$temp/REVISION"
(
    cd "$temp"
    sha256sum traceway* REVISION LICENSE > SHA256SUMS
    sha256sum --check SHA256SUMS
    tar -czf bundle.tar.gz traceway* SHA256SUMS REVISION LICENSE
)
name="traceway-rust-$revision-$suffix"
mkdir -p "$dest/$name"
mv "$temp"/traceway* "$temp"/{LICENSE,REVISION,SHA256SUMS} "$dest/$name/"
mv "$temp/bundle.tar.gz" "$dest/$name.tar.gz"
echo "$dest/$name.tar.gz"
