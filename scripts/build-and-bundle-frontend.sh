#!/bin/bash
set -e

if [[ $# -gt 1 || ( $# -eq 1 && "$1" != --localdist ) ]]; then
    echo "Usage: $0 [--localdist]" >&2
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

cd "$ROOT_DIR/frontend"

# Get current version from package.json
CURRENT_VERSION=$(node -p "require('./package.json').version")
echo "Current version: $CURRENT_VERSION"

# Ask if user wants to update version
read -r -p "Do you want to update the version? (y/N): " UPDATE_VERSION
if [[ "$UPDATE_VERSION" =~ ^[Yy]$ ]]; then
    read -r -p "Enter new version (current: $CURRENT_VERSION): " NEW_VERSION
    if [ -n "$NEW_VERSION" ]; then
        # Update version in package.json using npm
        npm version "$NEW_VERSION" --no-git-tag-version
        echo "Version updated to $NEW_VERSION"
    else
        echo "No version entered, keeping $CURRENT_VERSION"
    fi
fi

# Ask for billing path
read -r -p "Enter billing path (e.g., ../../traceway-cloud/frontend/src/lib/billing) or leave empty: " BILLING_PATH_INPUT
if [ -n "$BILLING_PATH_INPUT" ]; then
    export BILLING_PATH="$BILLING_PATH_INPUT"
    echo "BILLING_PATH set to: $BILLING_PATH"
else
    echo "Building without billing module"
fi

# Ask for cloud mode
read -r -p "Enable cloud mode? (y/N): " CLOUD_MODE_INPUT
if [[ "$CLOUD_MODE_INPUT" =~ ^[Yy]$ ]]; then
    export CLOUD_MODE=true
    echo "CLOUD_MODE enabled"
fi

# Ask for Turnstile site key
read -r -p "Enter Cloudflare Turnstile site key or leave empty to disable captcha: " TURNSTILE_SITE_KEY_INPUT
if [ -n "$TURNSTILE_SITE_KEY_INPUT" ]; then
    export PUBLIC_TURNSTILE_SITE_KEY="$TURNSTILE_SITE_KEY_INPUT"
    echo "Turnstile captcha enabled"
else
    echo "Building without Turnstile captcha"
fi

# Ask for Traceway URL
read -r -p "Enter Traceway connection string (e.g., token@https://host/api/report) or leave empty: " TRACEWAY_URL_INPUT
if [ -n "$TRACEWAY_URL_INPUT" ]; then
    export TRACEWAY_URL="$TRACEWAY_URL_INPUT"
    echo "Traceway self-monitoring enabled"
else
    echo "Building without Traceway self-monitoring"
fi

# Ask for sourcemap upload token
read -r -p "Enter sourcemap upload token or leave empty to skip upload: " SOURCEMAP_TOKEN_INPUT

# Build frontend
if [[ "${1:-}" = --localdist ]]; then
    npm ci
else
    npm install
fi
npm run build

# Clean and copy to backend static folder
rm -rf "$ROOT_DIR/backend/static/dist"
mkdir -p "$ROOT_DIR/backend/static/dist"
cp -R "$ROOT_DIR/frontend/build/"* "$ROOT_DIR/backend/static/dist/"

# Cloud embeds dist with the localdist build tag. Leave the checked-in
# self-hosted dashboard untouched when bundling a Cloud release.
if [[ "${1:-}" != --localdist ]]; then
    rm -rf "$ROOT_DIR/backend/static/frontend"
    mkdir -p "$ROOT_DIR/backend/static/frontend"
    cp -R "$ROOT_DIR/frontend/build/"* "$ROOT_DIR/backend/static/frontend/"
    echo "Committed frontend copy updated in backend/static/frontend/"
fi

if [ -n "$SOURCEMAP_TOKEN_INPUT" ]; then
    APP_VERSION=${NEW_VERSION:-$CURRENT_VERSION}
    echo "Uploading sourcemaps for version $APP_VERSION..."
    npx @tracewayapp/sourcemap-upload \
        --url https://cloud.tracewayapp.com \
        --token "$SOURCEMAP_TOKEN_INPUT" \
        --version "$APP_VERSION" \
        --directory "$ROOT_DIR/frontend/build"
    echo "Sourcemaps uploaded successfully"
fi

echo "Frontend built and bundled into backend/static/dist/"
