#!/bin/sh
set -eu

DATA_DIR="${LEGADO_DATA_DIR:-/data}"
mkdir -p "$DATA_DIR"
chown -R legado:legado "$DATA_DIR" 2>/dev/null || chmod 777 "$DATA_DIR" 2>/dev/null || true

if command -v gosu >/dev/null 2>&1 && id -u legado >/dev/null 2>&1; then
    exec gosu legado "$@"
else
    exec "$@"
fi
