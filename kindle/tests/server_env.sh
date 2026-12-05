# Sobe o servidor de referência num diretório temporário e importa os exemplos.
# Uso: source kindle/tests/server_env.sh  (da raiz do repositório)
# Define: WORK, PORT, PDSL_ADDRESS, PDSL_USER, PDSL_PASS, SERVER_PID.
BIN=$PWD/server/build/install/pdsl-server/bin/pdsl-server
[ -x "$BIN" ] || { echo "Compile o servidor: cd server && ./gradlew installDist"; exit 1; }

WORK=$(mktemp -d)
PORT=${PORT:-18080}
export PDSL_ADDRESS="http://127.0.0.1:$PORT" PDSL_USER=leitora PDSL_PASS=senha-de-teste-123
trap 'kill $SERVER_PID 2>/dev/null || true; rm -rf "$WORK"' EXIT
mkdir -p "$WORK/data" "$WORK/import"
python3 kindle/tests/make_samples.py "$WORK/import"

LANG=${LANG:-C.UTF-8} PDSL_PORT=$PORT PDSL_DATA_DIR=$WORK/data PDSL_IMPORT_DIR=$WORK/import \
PDSL_ADMIN_USERNAME=$PDSL_USER PDSL_ADMIN_PASSWORD=$PDSL_PASS \
  "$BIN" > "$WORK/server.log" 2>&1 &
SERVER_PID=$!
for _ in $(seq 60); do curl -sf "$PDSL_ADDRESS/.well-known/pdsl" >/dev/null && break; sleep 1; done

# Importa cada item da pasta pelo admin (precisa do cookie e do token CSRF).
export PDSL_JAR=$WORK/cookies
curl -sf -c "$PDSL_JAR" -o /dev/null --data-urlencode "username=$PDSL_USER" --data-urlencode "password=$PDSL_PASS" \
  "$PDSL_ADDRESS/admin/login"
# admin_import.sh NOME: importa um item da pasta de importação (usado também pelos testes).
export PDSL_IMPORT_CMD=$PWD/kindle/tests/admin_import.sh
for name in "Livro de Teste.epub" "Manual de Teste.pdf" "Manga Teste" "Saga Vol 1.cbz" "Saga Vol 2.cbz"; do
  "$PDSL_IMPORT_CMD" "$name"
done
