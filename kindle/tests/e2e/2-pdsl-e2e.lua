--[[
Teste de ponta a ponta dentro do KOReader de verdade (emulador Linux).
É um "user patch" do KOReader: roda depois que a interface sobe, conduz o plugin
como uma pessoa faria e grava o resultado em $PDSL_E2E_LOG. Usado por
kindle/tests/e2e_koreader.sh; não instale isso num aparelho.
]]
local Event = require("ui/event")
local UIManager = require("ui/uimanager")

local LOG = os.getenv("PDSL_E2E_LOG")
if not LOG then return end
local ADDRESS, USER, PASS = os.getenv("PDSL_ADDRESS"), os.getenv("PDSL_USER"), os.getenv("PDSL_PASS")
local SHOTS = os.getenv("PDSL_E2E_SHOTS")

local failures = 0
local function log(...)
    local parts = {}
    for i = 1, select("#", ...) do parts[#parts + 1] = tostring(select(i, ...)) end
    local f = io.open(LOG, "a")
    f:write(table.concat(parts, " "), "\n")
    f:close()
end
local function check(cond, what)
    if cond then log("ok   ", what) else failures = failures + 1; log("FALHA", what) end
end

local function fm() return require("apps/filemanager/filemanager").instance end
local function reader() return require("apps/reader/readerui").instance end

local function screenshot(name)
    if not SHOTS then return end
    local Screen = require("device").screen
    UIManager:forceRePaint()
    Screen:shot(SHOTS .. "/" .. name .. ".png")
end

-- Passos em sequência, com tempo para a interface reagir entre eles.
local steps, idx = {}, 0
local function step(delay, fn) steps[#steps + 1] = { delay = delay, fn = fn } end
local function run_next()
    idx = idx + 1
    local s = steps[idx]
    if not s then return end
    UIManager:scheduleIn(s.delay, function()
        local ok, err = xpcall(s.fn, debug.traceback)
        if not ok then failures = failures + 1; log("ERRO ", err) end
        run_next()
    end)
end

local state = {}

step(2, function()
    local p = fm().pdsl
    check(p ~= nil, "plugin carregado no gerenciador de arquivos")
    p:doLogin(ADDRESS, USER, PASS)
    check(p:isLoggedIn(), "login pelo plugin")
    state.p = p
end)

step(1, function()
    local p = state.p
    p:onPDSLShowCatalog()
    check(p.browser ~= nil, "catálogo aberto")
    local titles = {}
    for _, it in ipairs(p.browser.item_table) do titles[#titles + 1] = it.text end
    log("      itens da raiz:", table.concat(titles, " | "))
    check(#titles >= 3, "raiz tem atalhos e publicações")
    p.browser:openFeed("/catalog/recent", "Recentes")
    screenshot("1-catalogo")
end)

step(1, function()
    local p = state.p
    local api = p:api()
    local _, recent = api:feed("/catalog/recent")
    for _, pub in ipairs(recent.publications) do state[pub.title] = pub.id end
    -- Abre a tela da publicação como se tocasse no item.
    p.browser:showPublication(state["Livro de Teste"])
    screenshot("2-publicacao")
end)

step(1, function()
    local p = state.p
    UIManager:close(UIManager:getTopmostVisibleWidget())
    local _, pub = p:api():publication(state["Livro de Teste"])
    local ok, path = p:downloadFile(pub, pub.files[1])
    check(ok and path:match("%.epub$"), "download do EPUB: " .. tostring(path))
    state.epub = path
    local _, pdfpub = p:api():publication(state["Manual de Teste"])
    local ok2, path2 = p:downloadFile(pdfpub, pdfpub.files[1])
    check(ok2, "download do PDF")
    state.pdf = path2
    p:openBook(state.epub)
end)

step(6, function()
    local r = reader()
    check(r ~= nil and r.document.file == state.epub, "EPUB aberto no leitor")
    local p = r.pdsl
    check(p.book ~= nil, "leitor reconhece o livro do servidor")
    local loc = p:currentLocator()
    log("      posição após sincronizar:", loc and loc.href, loc and loc.chapterProgression, loc and loc.progression)
    check(loc and loc.href == "OEBPS/Text/c2.xhtml", "foi para o capítulo salvo pelo outro aparelho")
    check(loc and math.abs(loc.chapterProgression - 0.5) < 0.1, "meio do capítulo 2 (±10%)")
    screenshot("3-epub-sincronizado")
    -- Anotações do outro aparelho viraram destaque e marcador no KOReader.
    local anns = r.annotation.annotations
    local hl, bm
    for __, a in ipairs(anns) do
        if a.pdsl_id == "0193969e-b2b0-7000-8000-000000000001" then hl = a end
        if a.pdsl_id == "0193969e-b2b0-7000-8000-000000000002" then bm = a end
    end
    check(hl and hl.drawer and hl.text == "Parágrafo 10 do capítulo 2." and hl.note == "do celular", "destaque do celular no KOReader")
    check(hl and hl.color == "green", "cor do destaque")
    check(bm and not bm.drawer, "marcador do celular no KOReader")
    -- Cria um marcador aqui; ele deve subir ao fechar o livro.
    r.bookmark:toggleBookmark()
    -- Lê mais um pouco: três telas para a frente.
    for _ = 1, 3 do r:handleEvent(Event:new("GotoViewRel", 1)) end
    state.after = p:currentLocator()
    log("      depois de virar 3 páginas:", state.after.href, state.after.chapterProgression)
end)

step(1, function()
    -- Fechar o livro envia a posição (SPEC 6.4).
    reader():onClose()
end)

step(3, function()
    local p = fm().pdsl
    local ok, prog = p:api():getProgress(state["Livro de Teste"])
    check(ok, "servidor tem progresso do EPUB")
    log("      servidor:", prog.locator.href, prog.locator.chapterProgression, prog.deviceId)
    check(prog.deviceId == p.s.device_id, "progresso veio deste aparelho")
    check(prog.locator.href == state.after.href
        and math.abs(prog.locator.chapterProgression - state.after.chapterProgression) < 0.001,
        "posição enviada = posição lida")
    check(next(p.s.pending) == nil, "nada pendente")
    local aok, list = p:api():annotationsOf(state["Livro de Teste"])
    check(aok and #list == 3, "servidor tem 3 anotações (veio " .. tostring(aok and #list) .. ")")
    local kinds = {}
    for __, a in ipairs(list) do kinds[a.kind] = (kinds[a.kind] or 0) + 1 end
    check(kinds.bookmark == 2 and kinds.highlight == 1, "2 marcadores e 1 destaque no servidor")
    p:openBook(state.pdf)
end)

step(5, function()
    local r = reader()
    local p = r.pdsl
    local loc = p:currentLocator()
    check(loc and loc.type == "page" and loc.page == 4, "PDF abriu na página 4 salva no servidor (veio " .. tostring(loc and loc.page) .. ")")
    screenshot("4-pdf-sincronizado")
    r:handleEvent(Event:new("GotoPage", 7))
    -- Sincronizar agora (menu) envia sem esperar os 30 s.
    p:onPDSLSyncNow()
end)

step(2, function()
    local p = reader().pdsl
    local _, prog = p:api():getProgress(state["Manual de Teste"])
    check(prog.locator.page == 7 and prog.locator.pages == 10, "PDF: página 7 enviada (" .. tostring(prog.locator.page) .. ")")
    check(math.abs(prog.locator.progression - 0.7) < 0.001, "PDF: progression 0,7")
    reader():onClose()
end)

step(2, function()
    log(failures == 0 and "RESULTADO ok" or ("RESULTADO " .. failures .. " falha(s)"))
    UIManager:quit()
end)

run_next()
