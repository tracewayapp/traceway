#!/bin/bash
# Importers of the backend module ignore its replace directive, so its require
# must name the cli version that release-cli.yml tags from the release commit,
# or `go get github.com/tracewayapp/traceway/backend/v2` builds the MCP server
# of an older cli. The other modules below build the backend from this
# repository next to the cli, and Go refuses to load them unless they require
# at least the version the backend does.
set -euo pipefail

VERSION="${1:-}"
if ! [[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "usage: $0 X.Y.Z" >&2
    exit 1
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

for module in backend cli/test/contract examples/devtesting-embedded examples/embedded-backend-otel; do
    (cd "$ROOT_DIR/$module" && go mod edit -require="github.com/tracewayapp/traceway/cli/v2@v${VERSION}")
    echo "pinned cli v${VERSION} in $module/go.mod"
done
