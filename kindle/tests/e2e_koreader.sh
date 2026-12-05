#!/usr/bin/env bash
# Teste de ponta a ponta no KOReader de verdade (build Linux x86_64), sem tela (Xvfb).
#
#   KOREADER=/caminho/koreader-linux-x86_64/lib/koreader kindle/tests/e2e_koreader.sh [pasta-de-capturas]
#
# Outro aparelho grava uma posição no servidor; o KOReader faz login pelo plugin,
# baixa os livros, abre, confere que foi para a posição certa, vira páginas e
# confere que a posição nova chegou ao servidor.
set -euo pipefail
cd "$(dirname "$0")/../.."
KOREADER=${KOREADER:?defina KOREADER com a pasta lib/koreader do build Linux}
SHOTS=${1:-}
source kindle/tests/server_env.sh

# "Outro aparelho" lê o capítulo 2 do EPUB até a metade e o PDF até a página 4.
TOKEN=$(curl -sf -H 'Content-Type: application/json' \
  -d "{\"username\":\"$PDSL_USER\",\"password\":\"$PDSL_PASS\",\"device\":{\"name\":\"Celular\",\"client\":\"teste\"}}" \
  "$PDSL_ADDRESS/api/v0/sessions" | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
api() { curl -sf -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' "$@"; }
READ_AT=$(date -u -d '-1 minute' +%Y-%m-%dT%H:%M:%S.000Z)
api "$PDSL_ADDRESS/api/v0/catalog/recent" | python3 -c '
import json,sys
for p in json.load(sys.stdin)["publications"]: print(p["id"], p["title"].replace(" ", "_"))' > "$WORK/pubs"
EPUB_ID=$(awk '$2=="Livro_de_Teste"{print $1}' "$WORK/pubs")
PDF_ID=$(awk '$2=="Manual_de_Teste"{print $1}' "$WORK/pubs")
file_of() { api "$PDSL_ADDRESS/api/v0/publications/$1" | python3 -c 'import json,sys;print(json.load(sys.stdin)["files"][0]["id"])'; }
api -X PUT -o /dev/null "$PDSL_ADDRESS/api/v0/progress/$EPUB_ID" -d "{\"fileId\":\"$(file_of "$EPUB_ID")\",\"locator\":{\"type\":\"epub\",\"progression\":0.75,\"href\":\"OEBPS/Text/c2.xhtml\",\"chapterProgression\":0.5},\"readAt\":\"$READ_AT\"}"
api -X PUT -o /dev/null "$PDSL_ADDRESS/api/v0/progress/$PDF_ID" -d "{\"fileId\":\"$(file_of "$PDF_ID")\",\"locator\":{\"type\":\"page\",\"progression\":0.4,\"page\":4,\"pages\":10},\"readAt\":\"$READ_AT\"}"

# E deixa um destaque e um marcador no EPUB (SPEC 7).
NOW=$(date -u +%Y-%m-%dT%H:%M:%S.000Z)
EPUB_FILE=$(file_of "$EPUB_ID")
api -X PUT -o /dev/null "$PDSL_ADDRESS/api/v0/annotations/0193969e-b2b0-7000-8000-000000000001" -d "{\"publicationId\":\"$EPUB_ID\",\"fileId\":\"$EPUB_FILE\",\"kind\":\"highlight\",\"locator\":{\"type\":\"epub\",\"progression\":0.55,\"href\":\"OEBPS/Text/c2.xhtml\",\"chapterProgression\":0.05,\"text\":{\"highlight\":\"Parágrafo 10 do capítulo 2.\"}},\"end\":{\"type\":\"epub\",\"progression\":0.55,\"href\":\"OEBPS/Text/c2.xhtml\",\"chapterProgression\":0.06},\"color\":\"green\",\"note\":\"do celular\",\"createdAt\":\"$NOW\",\"updatedAt\":\"$NOW\"}"
api -X PUT -o /dev/null "$PDSL_ADDRESS/api/v0/annotations/0193969e-b2b0-7000-8000-000000000002" -d "{\"publicationId\":\"$EPUB_ID\",\"fileId\":\"$EPUB_FILE\",\"kind\":\"bookmark\",\"locator\":{\"type\":\"epub\",\"progression\":0.2,\"href\":\"OEBPS/Text/c1.xhtml\",\"chapterProgression\":0.4},\"createdAt\":\"$NOW\",\"updatedAt\":\"$NOW\"}"

# KOReader com dados próprios, o plugin deste repositório e o patch que conduz o teste.
export KO_HOME=$WORK/kohome
mkdir -p "$KO_HOME/plugins" "$KO_HOME/patches" "$KO_HOME/books"
cp -r kindle/pdsl.koplugin "$KO_HOME/plugins/"
cp kindle/tests/e2e/2-pdsl-e2e.lua "$KO_HOME/patches/"
cat > "$KO_HOME/settings.reader.lua" <<LUA
return {
    ["home_dir"] = "$KO_HOME/books",
    ["quickstart_shown_version"] = 999999999,
    ["first_run_done"] = true,
}
LUA
export PDSL_E2E_LOG=$WORK/e2e.log
[ -n "$SHOTS" ] && mkdir -p "$SHOTS" && export PDSL_E2E_SHOTS=$(realpath "$SHOTS")
( cd "$KOREADER" && SDL_AUDIODRIVER=dummy timeout 120 xvfb-run -a -s "-screen 0 1072x1448x24" ./reader.lua "$KO_HOME/books" ) \
  > "$WORK/koreader.log" 2>&1 || true
cat "$PDSL_E2E_LOG" 2>/dev/null || { echo "KOReader não gerou log"; tail -40 "$WORK/koreader.log"; exit 1; }
grep -q '^RESULTADO ok' "$PDSL_E2E_LOG" || { echo "--- KOReader"; grep -i 'pdsl\|error\|ERRO' "$WORK/koreader.log" | tail -30; exit 1; }
