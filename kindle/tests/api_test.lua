-- Teste de integração do pdslapi contra um servidor PDSL rodando.
-- Use run_integration.sh, que sobe o servidor de referência e importa exemplos.
package.path = "kindle/pdsl.koplugin/?.lua;kindle/tests/?.lua;" .. package.path
local Api = require("pdslapi")
local Core = require("pdslcore")
local t = require("minitest")

local ADDRESS = assert(os.getenv("PDSL_ADDRESS"), "defina PDSL_ADDRESS")
local USER, PASS = os.getenv("PDSL_USER"), os.getenv("PDSL_PASS")
local TMP = os.getenv("TMPDIR_TEST") or "/tmp"

local api, disc, pubs = nil, nil, {}

t.test("descoberta aceita endereço sem http://", function()
    local ok, res = Api.discover(ADDRESS:gsub("^http://", "") .. "/")
    t.ok(ok, tostring(res))
    disc = res
    t.ok(res.api:match("^http://.+/api/v0$"), res.api)
    t.eq(Core.versionStatus(res.pdsl), "ok")
    t.eq(res.pdsl, "0.2")
    for __, f in ipairs({ "annotations", "series", "catalog-events" }) do
        t.ok(Core.hasFeature(res.features, f), "falta a capacidade " .. f)
    end
end)

t.test("endereço errado dá erro legível", function()
    local ok, err, status = Api.discover("127.0.0.1:1")
    t.ok(not ok)
    t.ok(Api.errorText(err, status):match("Sem conexão"))
end)

t.test("senha errada = 401", function()
    local ok, _, status = Api:new{ api = disc.api }:login(USER, "errada", "teste")
    t.ok(not ok); t.eq(status, 401)
end)

t.test("login cria sessão do dispositivo", function()
    api = Api:new{ api = disc.api }
    local ok, res = api:login(USER, PASS, "KOReader (teste)")
    t.ok(ok, tostring(res))
    t.ok(res.token and res.deviceId)
end)

t.test("feeds da raiz, recentes e busca", function()
    local ok, root = api:feed("/catalog")
    t.ok(ok); t.eq(root.id, "root")
    local ok2, recent = api:feed("/catalog/recent")
    t.ok(ok2); t.ok(#recent.publications >= 5, "esperava 5 publicações")
    for _, p in ipairs(recent.publications) do pubs[p.title] = p end
    local ok3, found = api:search("Manual de")
    t.ok(ok3); t.eq(found.publications[1].title, "Manual de Teste")
end)

t.test("busca com filtros repetidos e ordenação (SPEC 4.3)", function()
    local ok, res = api:searchWith{ formats = { Core.CBZ, Core.PDF }, sort = "title" }
    t.ok(ok, tostring(res and res.detail))
    local titles = {}
    for __, p in ipairs(res.publications) do titles[#titles + 1] = p.title end
    t.eq(table.concat(titles, "|"), "Manga Teste|Manual de Teste|Saga 1|Saga 2")
    local ok2, res2 = api:searchWith{ identifiers = { "isbn:9788573517897" } }
    t.ok(ok2); t.eq(#res2.publications, 1); t.eq(res2.publications[1].title, "Livro de Teste")
    local ok3, res3 = api:searchWith{ q = "saga", languages = { "pt" }, sort = "series" }
    t.ok(ok3); t.eq(#res3.publications, 2); t.eq(res3.publications[1].title, "Saga 1")
    local ok4, _, status = api:searchWith{ sort = "inventada" }
    t.ok(not ok4); t.eq(status, 400)
end)

t.test("Api:all segue page.next sem repetir", function()
    local ok, items, first = api:all("/catalog/recent?size=2", "publications")
    t.ok(ok); t.eq(#items, 5); t.ok(first.page)
end)

t.test("cursor inválido = 400 invalid-cursor", function()
    local ok, err, status = api:feed("/catalog/recent?cursor=lixo")
    t.ok(not ok); t.ok(Api.isInvalidCursor(err, status), tostring(status))
end)

local saga_id
t.test("séries: objeto, volumes em ordem e próximo volume", function()
    local _, found = api:searchWith{ q = "Saga 1" }
    local pub = found.publications[1]
    t.ok(pub.series and pub.series.id, "publicação sem series.id")
    saga_id = pub.series.id
    local ok, series = api:series(saga_id)
    t.ok(ok); t.eq(series.name, "Saga"); t.eq(series.publicationCount, 2)
    local vok, vols = api:seriesVolumes(saga_id)
    t.ok(vok); t.eq(#vols, 2)
    Core.sortVolumes(vols)
    t.eq(Core.nextVolume(vols, pub.id).title, "Saga 2")
    local nok, nav = api:feed("/catalog/series")
    t.ok(nok); t.ok(#nav.navigation >= 1)
    t.ok(nav.navigation[1].href:match("^/series/.+/publications$"), nav.navigation[1].href)
end)

t.test("paginação com page.next relativo", function()
    local ok, page1 = api:feed("/catalog/recent?size=1")
    t.ok(ok); t.eq(#page1.publications, 1)
    t.ok(page1.page.next, "esperava próxima página")
    local ok2, page2 = api:feed(page1.page.next)
    t.ok(ok2); t.eq(#page2.publications, 1)
    t.ok(page2.publications[1].id ~= page1.publications[1].id)
end)

local function sha256(path)
    local h = io.popen("sha256sum '" .. path .. "'"):read("*l")
    return h and h:match("^(%x+)")
end

local pdf_pub, pdf_file
t.test("publicação e download com sha256 conferido", function()
    local ok, pub = api:publication(pubs["Manual de Teste"].id)
    t.ok(ok)
    pdf_pub, pdf_file = pub, pub.files[1]
    t.eq(pdf_file.mediaType, Core.PDF); t.eq(pdf_file.pages, 10)
    local path = TMP .. "/manual.pdf"
    local dok, res = api:download(pdf_file.href, path)
    t.ok(dok, tostring(res))
    t.eq(sha256(path), pdf_file.sha256)
    local f = io.open(path .. ".part"); t.ok(f == nil, "sobrou .part")
end)

t.test("publicação em partes vira sequência", function()
    local ok, pub = api:publication(pubs["Manga Teste"].id)
    t.ok(ok)
    local seq = Core.sequenceOf(pub, pub.files[1])
    t.eq(#seq, 2)
    t.eq(seq[1].pages, 3); t.eq(seq[2].pages, 2)
    t.eq(Core.round4(Core.pageProgression(seq, seq[2].id, 1)), 0.8)
end)

t.test("sem progresso = 404", function()
    local ok, _, status = api:getProgress(pdf_pub.id)
    t.ok(not ok); t.eq(status, 404)
end)

local now = os.time()
t.test("PUT de progresso grava e GET devolve", function()
    local entry = {
        fileId = pdf_file.id, fileSha256 = pdf_file.sha256,
        locator = Core.pageLocator(0.4, 4, 10),
        readAt = Core.formatTime(now),
    }
    local ok, res, status = api:putProgress(pdf_pub.id, entry)
    t.ok(ok, tostring(status)); t.eq(res.locator.page, 4)
    local gok, got = api:getProgress(pdf_pub.id)
    t.ok(gok); t.eq(got.locator.page, 4); t.eq(got.fileId, pdf_file.id)
    t.eq(Core.parseTime(got.readAt), Core.parseTime(entry.readAt))
end)

t.test("PUT mais antigo = 409 com o progresso atual", function()
    local ok, res, status = api:putProgress(pdf_pub.id, {
        fileId = pdf_file.id, locator = Core.pageLocator(0.2, 2, 10),
        readAt = Core.formatTime(now - 60),
    })
    t.ok(not ok); t.eq(status, 409); t.eq(res.locator.page, 4)
end)

t.test("localizador epub aceito", function()
    local ok, pub = api:publication(pubs["Livro de Teste"].id)
    t.ok(ok)
    local f = pub.files[1]
    t.eq(f.mediaType, Core.EPUB)
    local pok, res, status = api:putProgress(pub.id, {
        fileId = f.id, fileSha256 = f.sha256,
        locator = Core.epubLocator(0.6, "OEBPS/Text/c2.xhtml", 0.2),
        readAt = Core.formatTime(now),
    })
    t.ok(pok, tostring(status) .. " " .. tostring(res and res.detail))
    -- Os capítulos do servidor usam o mesmo href que o crengine gera pelo spine.
    local hrefs = {}
    for _, c in ipairs(f.chapters or {}) do hrefs[#hrefs + 1] = c.href end
    t.eq(hrefs[2], "OEBPS/Text/c2.xhtml")
end)

local ann_pub, ann_file
local function annotation(fields)
    local a = {
        id = Core.uuid7(), publicationId = ann_pub.id, fileId = ann_file.id, fileSha256 = ann_file.sha256,
        createdAt = Core.formatTime(now), updatedAt = Core.formatTime(now), deleted = false,
    }
    for k, v in pairs(fields) do a[k] = v end
    return a
end

t.test("anotações: criar, reenviar, conflito e lápide (SPEC 7.3)", function()
    local _, pub = api:publication(pubs["Livro de Teste"].id)
    ann_pub, ann_file = pub, pub.files[1]
    local loc = Core.epubLocator(0.6, "OEBPS/Text/c2.xhtml", 0.2)
    loc.text = { highlight = "Parágrafo 10 do capítulo 2.", before = "capítulo 2.", after = "Parágrafo 11" }
    local hl = annotation{ kind = "highlight", locator = loc, ["end"] = Core.epubLocator(0.61, "OEBPS/Text/c2.xhtml", 0.21),
                           color = "pink", style = "underline", note = "nota" }
    local ok, res, status = api:putAnnotation(hl)
    t.ok(ok, tostring(status) .. " " .. tostring(res and res.detail)); t.eq(status, 201)
    ok, _, status = api:putAnnotation(hl)
    t.ok(ok); t.eq(status, 200)
    -- Versão mais velha com outro conteúdo: 409 e o servidor devolve a atual.
    local old = annotation{ id = hl.id, kind = "highlight", locator = loc, ["end"] = hl["end"], note = "velha",
                            updatedAt = Core.formatTime(now - 60) }
    ok, res, status = api:putAnnotation(old)
    t.ok(not ok); t.eq(status, 409); t.eq(res.note, "nota")
    -- Marcador simples e nota em página.
    local bm = annotation{ kind = "bookmark", locator = Core.epubLocator(0.3, "OEBPS/Text/c1.xhtml", 0.6) }
    t.ok((api:putAnnotation(bm)))
    local ok2, list = api:annotationsOf(ann_pub.id)
    t.ok(ok2); t.eq(#list, 2)
    -- Apagar: lápide some da lista sem since.
    local ok3, _, st3 = api:putAnnotation{ id = bm.id, publicationId = ann_pub.id, kind = "bookmark",
        createdAt = bm.createdAt, updatedAt = Core.formatTime(now + 1), deleted = true }
    t.ok(ok3, tostring(st3))
    local _, list2 = api:annotationsOf(ann_pub.id)
    t.eq(#list2, 1); t.eq(list2[1].id, hl.id)
end)

t.test("anotação de PDF precisa de rects entre 0 e 1", function()
    local _, pub = api:publication(pubs["Manual de Teste"].id)
    ann_pub, ann_file = pub, pub.files[1]
    local hl = annotation{ kind = "highlight", locator = Core.pageLocator(0.3, 3, 10),
                           rects = Core.normalizeRects({ { x = 61.2, y = 237.6, w = 465.12, h = 27.72 } }, 612, 792) }
    local ok, _, status = api:putAnnotation(hl)
    t.ok(ok, tostring(status))
    local bad = annotation{ kind = "highlight", locator = Core.pageLocator(0.3, 3, 10), rects = {} }
    local ok2, _, status2 = api:putAnnotation(bad)
    t.ok(not ok2); t.eq(status2, 400)
end)

t.test("mudanças no catálogo: ponto de partida, novo volume e 410", function()
    local ok, changes, since = api:catalogChanges(nil)
    t.ok(ok); t.eq(#changes, 0); t.ok(since, "sem until")
    local rc = os.execute(os.getenv("PDSL_IMPORT_CMD") .. " Extra.cbz")
    t.ok(rc == 0 or rc == true, "importação do Extra.cbz falhou")
    local ok2, changes2, until2 = api:catalogChanges(since)
    t.ok(ok2); t.eq(#changes2, 1)
    local c = changes2[1]
    t.eq(c.type, "publication.added"); t.eq(c.publication.title, "Saga 3")
    t.ok(Core.isNewer(until2, since) or until2 == since)
    local notes = Core.notificationsFor(changes2, { reading = {}, series = { [saga_id] = true }, prefs = {} })
    t.eq(#notes, 1); t.eq(notes[1].text, "Novo volume de Saga: volume 3")
    local ok3, _, _, status3 = api:catalogChanges("2000-01-01T00:00:00.000Z")
    t.ok(ok3 or status3 == 410, "esperava lista ou 410")
end)

t.test("progress?since lista as mudanças", function()
    local ok, res = api:progressSince(Core.formatTime(now - 3600))
    t.ok(ok); t.ok(#res.progress >= 2)
    t.ok(Core.isNewer(res.progress[1].readAt, "2000-01-01T00:00:00Z"))
end)

t.test("logout revoga o token", function()
    local ok = api:logout()
    t.ok(ok)
    local fok, _, status = api:feed("/catalog")
    t.ok(not fok); t.eq(status, 401)
end)

t.done()
