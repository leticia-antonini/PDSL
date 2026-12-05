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
    t.eq(res.pdsl, "0.1")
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
    t.ok(ok2); t.ok(#recent.publications >= 3, "esperava 3 publicações")
    for _, p in ipairs(recent.publications) do pubs[p.title] = p end
    local ok3, found = api:search("Manual de")
    t.ok(ok3); t.eq(found.publications[1].title, "Manual de Teste")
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
