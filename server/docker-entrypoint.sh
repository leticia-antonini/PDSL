#!/bin/sh
# Bind-mounted ./data is created by Docker as root; hand it to the pdsl user, then drop privileges.
set -e
if [ "$(id -u)" = "0" ]; then
    mkdir -p "$PDSL_DATA_DIR"
    if [ "$(stat -c %u "$PDSL_DATA_DIR")" != "1000" ]; then chown -R 1000:1000 "$PDSL_DATA_DIR"; fi
    exec setpriv --reuid=1000 --regid=1000 --init-groups /opt/pdsl/bin/pdsl-server "$@"
fi
exec /opt/pdsl/bin/pdsl-server "$@"
