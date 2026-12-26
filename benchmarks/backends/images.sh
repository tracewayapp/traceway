#!/usr/bin/env bash
# Builds the image of a server from a commit:
#   ./images.sh NAME go|rust|java REF [STORAGES] [PATCH]
# for example:
#   ./images.sh go go main
#   ./images.sh java-tuned java e8697fc95 "sqlite duckdb pgch" java-tuned.patch
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
name=$1 language=$2 ref=$3 storages=${4:-sqlite duckdb pgch} patch=${5:-}

tree=$(mktemp -d)/tree
git -C "$here" worktree add -q --detach "$tree" "$ref"
trap 'git -C "$here" worktree remove --force "$tree"' EXIT
[ -z "$patch" ] || git -C "$tree" apply "$(cd "$here" && realpath "$patch")"

declare -A go=([sqlite]=Dockerfile.sqlite [duckdb]=Dockerfile.duckdb [pgch]=Dockerfile.minimal)
for storage in $storages; do
  image=tw-bench:$name-$storage
  if [ "$language" = go ]; then
    docker build -q -t "$image" -f "$tree/${go[$storage]}" "$tree"
  else
    docker build -q -t "$image" -f "$tree/Dockerfile.$language-experimental" --build-arg "STORAGE=$storage" "$tree"
  fi
  echo "$image is $(git -C "$here" log -1 --format='%h %s' "$ref")${patch:+ with $patch}"
done
