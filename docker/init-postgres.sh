#!/bin/bash
set -e

PG_DATA="/var/lib/postgresql/data"
PG_BIN=$(ls -d /usr/lib/postgresql/*/bin | head -1)
# PG_VERSION only proves that initdb finished. A start interrupted before the
# traceway role and database existed would skip them on every later start, and
# the data directory outlives the container on a persistent volume, so setup
# runs until it records this marker.
SETUP_DONE="$PG_DATA/traceway-setup-done"

if [ -z "$PG_BIN" ]; then
    echo "ERROR: Could not find PostgreSQL binaries"
    exit 1
fi

echo "Using PostgreSQL binaries from: $PG_BIN"

if [ ! -s "$PG_DATA/PG_VERSION" ]; then
    echo "Initializing PostgreSQL data directory..."

    mkdir -p "$PG_DATA"
    chown postgres:postgres "$PG_DATA"
    chmod 700 "$PG_DATA"

    runuser -u postgres -- "$PG_BIN/initdb" -D "$PG_DATA"

    cat > "$PG_DATA/pg_hba.conf" << 'EOF'
local   all   all                 trust
host    all   all   127.0.0.1/32  trust
host    all   all   ::1/128       trust
EOF

    cat >> "$PG_DATA/postgresql.conf" << 'EOF'
listen_addresses = '127.0.0.1'
port = 5432
max_connections = 100
shared_buffers = 128MB
log_destination = 'stderr'
logging_collector = off
EOF
fi

if [ ! -e "$SETUP_DONE" ]; then
    runuser -u postgres -- "$PG_BIN/pg_ctl" -D "$PG_DATA" -w start
    # A failed setup must not leave this server holding the data directory,
    # or every retry fails to start it again.
    trap 'runuser -u postgres -- "$PG_BIN/pg_ctl" -D "$PG_DATA" -m fast -w stop' EXIT

    runuser -u postgres -- psql -v ON_ERROR_STOP=1 << 'EOF'
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'traceway') THEN
        CREATE USER traceway WITH PASSWORD '';
    END IF;
END
$$;
SELECT 'CREATE DATABASE traceway OWNER traceway'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'traceway') \gexec
EOF

    runuser -u postgres -- "$PG_BIN/pg_ctl" -D "$PG_DATA" -w stop
    trap - EXIT
    runuser -u postgres -- touch "$SETUP_DONE"

    echo "PostgreSQL initialized successfully."
fi

echo "Starting PostgreSQL..."
exec runuser -u postgres -- "$PG_BIN/postgres" -D "$PG_DATA"
