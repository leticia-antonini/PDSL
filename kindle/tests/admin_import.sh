#!/usr/bin/env bash
# Importa um item da pasta de importação pelo admin. Precisa de PDSL_ADDRESS e
# PDSL_JAR (cookie de admin), definidos por server_env.sh.
set -euo pipefail
CSRF=$(curl -sf -b "$PDSL_JAR" "$PDSL_ADDRESS/admin/import" | grep -o 'name="csrf" value="[^"]*"' | head -1 | sed 's/.*value="//;s/"$//')
LOC=$(curl -sf -b "$PDSL_JAR" -o /dev/null -w '%{redirect_url}' --data-urlencode "csrf=$CSRF" --data-urlencode "name=$1" \
  "$PDSL_ADDRESS/admin/import")
case "$LOC" in *err=*) echo "falha ao importar $1: $LOC" >&2; exit 1;; esac
