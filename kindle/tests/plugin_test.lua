-- Roda o plugin (main.lua e módulos) com imitações do KOReader contra o
-- servidor de referência. Confere o caminho completo: login, download, abrir
-- o livro, posição e anotações de outro aparelho, mudanças locais, envio ao
-- fechar, exclusões e avisos de novidades. Use run_integration.sh.
package.path = "kindle/pdsl.koplugin/?.lua;kindle/tests/?.lua;" .. package.path
local K = require("kostubs")
local Api = require("pdslapi")
local Core = require("pdslcore")
local PDSL = require("main")
local t = require("minitest")

local ADDRESS, USER, PASS = os.getenv("PDSL_ADDRESS"), os.getenv("PDSL_USER"), os.getenv("PDSL_PASS")
local TMP = os.getenv("TMPDIR_TEST") or "/tmp"

local fm = PDSL:new{ ui = { menu = { registerToMainMenu = function() end } } }
local other = Api:new{}
os.execute("sleep 2") -- posições do api_test ficam no passado
local now = os.time()
local st = {}

t.test("login pelo plugin guarda versão e capacidades", function()
    fm.s.download_dir = TMP .. "/livros"
    fm:doLogin(ADDRESS, USER, PASS)
    t.ok(fm:isLoggedIn(), "não logou")
    t.eq(fm.s.pdsl_version, "0.2")
    t.ok(Core.hasFeature(fm.s.features, "annotations"))
    -- "Outro aparelho" da mesma conta.
    local ok, disc = Api.discover(ADDRESS)
    other.api = disc.api
    t.ok(ok and other:login(USER, PASS, "Celular"))
end)

t.test("download do EPUB fica vinculado à publicação", function()
    local _, found = fm:api():searchWith{ q = "Livro de Teste" }
    local _, pub = fm:api():publication(found.publications[1].id)
    st.pub, st.file = pub, pub.files[1]
    local ok, path = fm:downloadFile(pub, st.file)
    t.ok(ok, tostring(path))
    st.path = path
    t.eq(fm:localPath(st.file.id), path)
    t.ok(fm:hasLocalCopy(pub.id))
end)

t.test("download grava título e autores para a biblioteca do KOReader", function()
    local DocSettings = require("docsettings")
    local file = DocSettings:findCustomMetadataFile(st.path)
    t.ok(file, "sem custom_metadata.lua")
    local props = DocSettings.openSettingsFile(file):readSetting("custom_props")
    t.eq(props.title, Core.localProps(st.pub, st.file).title)
    t.ok(props.title:find("Livro de Teste", 1, true), props.title)
    t.ok(fm.s.books[st.path].localProps ~= nil)
    local refreshed = false
    for __, ev in ipairs(K.events) do
        if ev.name == "InvalidateMetadataCache" and ev.args[1] == st.path then refreshed = true end
    end
    t.ok(refreshed, "não avisou o cache de livros")
end)

t.test("volume de série baixado leva série e número", function()
    local _, found = fm:api():searchWith{ q = "Saga" }
    local pub
    for __, p in ipairs(found.publications or {}) do
        if p.series and p.series.position == 1 then pub = p end
    end
    t.ok(pub, "Saga Vol 1 não achado")
    local _, full = fm:api():publication(pub.id)
    local ok, path = fm:downloadFile(full, full.files[1])
    t.ok(ok, tostring(path))
    local DocSettings = require("docsettings")
    local props = DocSettings.openSettingsFile(DocSettings:findCustomMetadataFile(path)):readSetting("custom_props")
    t.eq(props.series, full.series.name)
    t.eq(props.series_index, 1)
    st.saga_path = path
end)

t.test("capa do servidor vira capa personalizada do livro", function()
    local _, found = fm:api():searchWith{ q = "Manual de Teste" }
    local _, full = fm:api():publication(found.publications[1].id)
    t.ok(full.cover, "o servidor de referência gera capa para PDF")
    local ok, path = fm:downloadFile(full, full.files[1])
    t.ok(ok, tostring(path))
    local DocSettings = require("docsettings")
    local cover = DocSettings:findCustomCoverFile(path)
    t.ok(cover and cover:match("%.jpg$"), tostring(cover))
    t.eq(fm.s.books[path].coverSet, full.updatedAt)
    -- A mesma versão da publicação não baixa a capa de novo.
    t.ok(not fm:downloadCover(path, full))
    -- Capa escolhida pela pessoa (sem coverSet) não é trocada.
    fm.s.books[path].coverSet = nil
    full.updatedAt = "2099-01-01T00:00:00Z"
    t.ok(not fm:downloadCover(path, full))
end)

t.test("título mudado à mão fica; dados novos do servidor entram", function()
    local DocSettings = require("docsettings")
    local path = st.saga_path
    local cs = DocSettings.openSettingsFile(DocSettings:findCustomMetadataFile(path))
    cs.data.custom_props.title = "Meu título"
    cs:flushCustomMetadata(path)
    local b = fm.s.books[path]
    local pub = {}
    for k, v in pairs(fm.s.pubs[b.publicationId]) do pub[k] = v end
    pub.authors = { { name = "Autora Nova" } }
    fm:writeLocalMetadata(path, pub, nil, false)
    local props = DocSettings.openSettingsFile(DocSettings:findCustomMetadataFile(path)):readSetting("custom_props")
    t.eq(props.title, "Meu título")
    t.eq(props.authors, "Autora Nova")
end)

t.test("livros antigos ganham metadados uma vez, sem rede", function()
    local b = fm.s.books[st.path]
    b.localProps = nil
    os.remove(K.sdrDir(st.path) .. "/custom_metadata.lua")
    fm.s.local_meta_done = nil
    fm:backfillLocalMetadata()
    t.ok(require("docsettings"):findCustomMetadataFile(st.path))
    t.ok(fm.s.local_meta_done)
end)

local HL, BM = Core.uuid7(), Core.uuid7()
t.test("outro aparelho grava posição, destaque e marcador", function()
    local readAt = Core.formatTime(now - 1)
    t.ok((other:putProgress(st.pub.id, { fileId = st.file.id, locator = Core.epubLocator(0.75, "OEBPS/Text/c2.xhtml", 0.5), readAt = readAt })))
    local loc = Core.epubLocator(0.55, "OEBPS/Text/c2.xhtml", 0.05)
    loc.text = { highlight = "Parágrafo 10 do capítulo 2." }
    local base = { publicationId = st.pub.id, fileId = st.file.id, createdAt = readAt, updatedAt = readAt }
    local hl = { id = HL, kind = "highlight", locator = loc, ["end"] = Core.epubLocator(0.55, "OEBPS/Text/c2.xhtml", 0.06),
                 color = "green", note = "do celular" }
    for k, v in pairs(base) do hl[k] = v end
    local bm = { id = BM, kind = "bookmark", locator = Core.epubLocator(0.2, "OEBPS/Text/c1.xhtml", 0.4) }
    for k, v in pairs(base) do bm[k] = v end
    local ok1, r1, s1 = other:putAnnotation(hl)
    t.ok(ok1, tostring(s1) .. " " .. tostring(type(r1) == "table" and r1.detail))
    t.ok((other:putAnnotation(bm)))
end)

local doc, ui, reader
local function find(id)
    for i, a in ipairs(ui.annotation.annotations) do
        if a.pdsl_id == id then return a, i end
    end
end

t.test("abrir o livro aplica posição e anotações do outro aparelho", function()
    doc = K.epubDocument(st.path, 2)
    ui = K.readerUI(doc)
    reader = PDSL:new{ ui = ui }
    reader:onReaderReady()
    t.ok(reader.book, "livro não reconhecido")
    local loc = reader:currentLocator()
    t.eq(loc.href, "OEBPS/Text/c2.xhtml")
    t.ok(math.abs(loc.chapterProgression - 0.5) < 0.01, tostring(loc.chapterProgression))
    local hl = find(HL)
    t.ok(hl, "destaque não chegou")
    t.eq(hl.drawer, "lighten"); t.eq(hl.color, "green"); t.eq(hl.note, "do celular")
    t.eq(hl.text, "Parágrafo 10 do capítulo 2.")
    t.eq(hl.pos0, doc.xp(2, 11, 0))
    local bm = find(BM)
    t.ok(bm and not bm.drawer, "marcador não chegou")
    t.eq(Core.fragmentIndex(bm.page), 1)
end)

local NEW
t.test("mudanças no KOReader sobem ao fechar o livro", function()
    -- Lê mais um pouco.
    doc.cur = 1800
    reader:onPageUpdate()
    -- Novo destaque, nota editada e marcador apagado.
    table.insert(ui.annotation.annotations, {
        page = doc.xp(1, 20), pos0 = doc.xp(1, 20), pos1 = doc.xp(1, 20, 27),
        text = "Parágrafo 19 do capítulo 1.", drawer = "underscore", color = "red",
        datetime = "2026-12-05 10:00:00",
    })
    find(HL).note = "editada"
    local _, bi = find(BM)
    table.remove(ui.annotation.annotations, bi)
    reader:onAnnotationsModified()
    reader:onCloseDocument()

    local _, prog = fm:api():getProgress(st.pub.id)
    t.eq(prog.deviceId, fm.s.device_id)
    t.ok(math.abs(prog.locator.chapterProgression - 0.8) < 0.01, tostring(prog.locator.chapterProgression))
    local ok, list = fm:api():annotationsOf(st.pub.id)
    t.ok(ok)
    local byid = {}
    for __, a in ipairs(list) do byid[a.id] = a end
    t.ok(byid[HL] and byid[HL].note == "editada", "nota editada não subiu")
    t.ok(not byid[BM], "marcador apagado continua no servidor")
    for __, a in pairs(byid) do
        if a.locator.text and a.locator.text.highlight == "Parágrafo 19 do capítulo 1." then NEW = a end
    end
    t.ok(NEW, "destaque novo não subiu")
    t.eq(NEW.kind, "highlight"); t.eq(NEW.style, "underline"); t.eq(NEW.color, "pink")
    t.eq(NEW.locator.href, "OEBPS/Text/c1.xhtml"); t.eq(NEW.locator.text.highlight, "Parágrafo 19 do capítulo 1.")
    t.eq(NEW["end"].href, "OEBPS/Text/c1.xhtml")
    t.eq(next(fm.s.ann_pending), nil)
end)

t.test("exclusão em outro aparelho remove o destaque daqui", function()
    t.ok((other:putAnnotation{ id = HL, publicationId = st.pub.id, kind = "highlight",
        createdAt = Core.formatTime(now - 1), updatedAt = Core.formatTime(now + 90), deleted = true }))
    -- Reabre o mesmo livro (as anotações do KOReader persistem no .sdr).
    local keep = ui.annotation.annotations
    ui = K.readerUI(doc)
    ui.annotation.annotations = keep
    reader = PDSL:new{ ui = ui }
    reader:onReaderReady()
    t.ok(not find(HL), "destaque apagado continua aqui")
    t.ok(find(NEW.id), "destaque daqui sumiu")
end)

t.test("sem rede a anotação fica pendente e sobe ao reconectar", function()
    K.online = false
    table.insert(ui.annotation.annotations, { page = doc.xp(2, 50), datetime = "2026-12-05 10:05:00", note = "offline" })
    reader:onCloseDocument()
    local n = 0
    for __ in pairs(fm.s.ann_pending) do n = n + 1 end
    t.eq(n, 1)
    K.online = true
    reader:onNetworkConnected()
    t.eq(next(fm.s.ann_pending), nil)
    local _, list = fm:api():annotationsOf(st.pub.id)
    local found
    for __, a in ipairs(list) do if a.note == "offline" then found = a end end
    t.ok(found and found.kind == "bookmark", "marcador offline não subiu")
end)

t.test("novidades: novo volume de série que estou lendo vira aviso", function()
    local _, saga = fm:api():searchWith{ q = "Saga 1" }
    local saga1 = saga.publications[1]
    t.ok((other:putProgress(saga1.id, { fileId = select(2, fm:api():publication(saga1.id)).files[1].id,
        locator = Core.pageLocator(1, 1, 1), readAt = Core.formatTime(now) })))
    fm.s.changes_until = nil
    fm.news:poll(true) -- ponto de partida
    t.ok(fm.s.changes_until)
    local rc = os.execute(os.getenv("PDSL_IMPORT_CMD") .. " Extra.cbz")
    t.ok(rc == 0 or rc == true, "importação falhou")
    fm.news:poll(true)
    local box = K.last("ConfirmBox")
    t.ok(box, "nenhum aviso mostrado")
    t.eq(box.text, "Novo volume de Saga: volume 3")
    t.eq(fm.s.news[1].text, "Novo volume de Saga: volume 3")
end)

t.test("fim do volume oferece o próximo da série", function()
    local _, saga = fm:api():searchWith{ q = "Saga 2" }
    local _, pub = fm:api():publication(saga.publications[1].id)
    K.shown = {}
    t.ok(fm:offerNextVolume(pub, pub.files[1]))
    t.ok(K.last("ConfirmBox").text:match("volume 3"), K.last("ConfirmBox").text)
end)

t.test("ao conectar, baixa o que falta da biblioteca, um por vez", function()
    t.eq(fm:autoMode(), "all")
    fm:onNetworkConnected()
    local _, pubs = fm:api():all("/catalog/recent", "publications")
    fm:startAutoDownload(false)
    t.ok(fm.auto_run, "não montou a fila")
    local steps = 0
    while fm.auto_run and steps < 50 do
        fm:autoDownloadStep()
        steps = steps + 1
    end
    t.ok(not fm.auto_run, "não terminou")
    for __, p in ipairs(pubs) do
        local files = Core.autoFiles(p, function(id) return fm:localPath(id) ~= nil end)
        t.ok(#files > 0, p.title)
        for __, f in ipairs(files) do
            t.ok(fm:localPath(f.id), "faltou " .. tostring(p.title) .. " " .. Core.fileLabel(f))
        end
    end
    -- Nada novo: a fila nem começa.
    fm:startAutoDownload(false)
    t.ok(not fm.auto_run)
end)

t.test("livro apagado pela pessoa não volta sozinho", function()
    local victim
    for path, b in pairs(fm.s.books) do
        if b.title and b.title:find("Saga", 1, true) then victim = path end
    end
    t.ok(victim)
    os.remove(victim)
    fm:startAutoDownload(false)
    t.ok(not fm.auto_run, "quis baixar de novo")
end)

t.test("durante a leitura não baixa; desligado não baixa", function()
    fm.s.auto_files = {}
    fm.ui.document = {}
    fm:startAutoDownload(false)
    t.ok(not fm.auto_run)
    fm.ui.document = nil
    fm:setAutoMode("off")
    fm:startAutoDownload(false)
    t.ok(not fm.auto_run)
    fm:setAutoMode("all")
    fm.auto_scheduled = false
end)

t.test("nada estourou nos avisos de log", function()
    t.eq(K.warns or 0, 0)
end)

t.done()
