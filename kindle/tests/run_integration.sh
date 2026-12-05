#!/usr/bin/env bash
# Teste de integração do cliente HTTP (pdslapi) contra o servidor de referência.
# Requisitos: luajit (ou lua5.1), lua-socket, lua-json, python3, curl e o
# servidor compilado (cd server && ./gradlew installDist).
set -euo pipefail
cd "$(dirname "$0")/../.."
source kindle/tests/server_env.sh

LUA=$(command -v luajit || command -v lua5.1)
TMPDIR_TEST=$WORK "$LUA" kindle/tests/api_test.lua || { echo "--- log do servidor"; tail -40 "$WORK/server.log"; exit 1; }
TMPDIR_TEST=$WORK "$LUA" kindle/tests/plugin_test.lua || { echo "--- log do servidor"; tail -40 "$WORK/server.log"; exit 1; }
