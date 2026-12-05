-- Testes das regras puras (pdslcore). Rodar da raiz do repositório:
--   luajit kindle/tests/core_test.lua
package.path = "kindle/pdsl.koplugin/?.lua;kindle/tests/?.lua;" .. package.path
local Core = require("pdslcore")
local t = require("minitest")

t.test("datas RFC 3339 ida e volta", function()
    local s = "2026-12-05T11:40:03.120Z"
    local e = Core.parseTime(s)
    t.eq(Core.formatTime(e), s)
    t.eq(Core.parseTime("1970-01-01T00:00:00Z"), 0)
    t.eq(Core.parseTime("2026-12-05T08:40:03.120-03:00"), e)
    t.eq(Core.parseTime("lixo"), nil)
end)

t.test("isNewer compara instantes, não texto", function()
    t.ok(Core.isNewer("2026-12-05T11:40:04Z", "2026-12-05T11:40:03.999Z"))
    t.ok(not Core.isNewer("2026-12-05T11:40:03.000Z", "2026-12-05T11:40:03Z"))
    t.ok(Core.isNewer("2026-12-05T11:40:03Z", nil))
end)

local pub_parts = {
    id = "p1",
    files = {
        { id = "c2", mediaType = Core.PDF, pages = 48, part = { index = 2 } },
        { id = "c1", mediaType = Core.PDF, pages = 48, part = { index = 1 } },
        { id = "c3", mediaType = Core.PDF, pages = 4, part = { index = 3 } },
        { id = "e", mediaType = Core.EPUB },
    },
}

t.test("progressão de página igual ao exemplo da SPEC (42/232)", function()
    local f = { id = "a", mediaType = Core.PDF, pages = 232 }
    t.eq(Core.round4(Core.pageProgression({ f }, "a", 42)), 0.181)
end)

t.test("sequência de partes e progressão global", function()
    local seq = Core.sequenceOf(pub_parts, pub_parts.files[1])
    t.eq(#seq, 3)
    t.eq(seq[1].id, "c1")
    t.eq(Core.pageProgression(seq, "c2", 10), (48 + 10) / 100)
    local pos = Core.positionFor(seq, 0.58)
    t.eq(pos.file.id, "c2")
    t.eq(pos.page, 10)
    pos = Core.positionFor(seq, 1)
    t.eq(pos.file.id, "c3")
    t.eq(pos.page, 4)
    pos = Core.positionFor(seq, 0)
    t.eq(pos.file.id, "c1")
    t.eq(pos.page, 1)
end)

t.test("planRestore: mesmo arquivo usa página exata", function()
    local f = { id = "a", mediaType = Core.PDF, pages = 232, sha256 = "x" }
    local pub = { id = "p", files = { f } }
    local plan = Core.planRestore(pub, f, {
        fileId = "a", fileSha256 = "x",
        locator = { type = "page", progression = 0.181, page = 42, pages = 232 },
    })
    t.eq(plan.kind, "exact")
    t.eq(plan.page, 42)
end)

t.test("planRestore: arquivo trocado com menos páginas cai para a fração", function()
    local f = { id = "a", mediaType = Core.PDF, pages = 100, sha256 = "novo" }
    local pub = { id = "p", files = { f } }
    local plan = Core.planRestore(pub, f, {
        fileId = "a", fileSha256 = "velho",
        locator = { type = "page", progression = 0.5, page = 150, pages = 300 },
    })
    t.eq(plan.kind, "approx")
    t.eq(plan.page, 50)
end)

t.test("planRestore: contagem local diferente da do servidor usa a fração", function()
    local f = { id = "a", mediaType = Core.CBZ, pages = 20 }
    local plan = Core.planRestore({ id = "p", files = { f } }, f,
        { fileId = "a", locator = { type = "page", progression = 0.5, page = 18, pages = 20 } },
        { a = 10 })
    t.eq(plan.kind, "approx")
    t.eq(plan.page, 5)
end)

t.test("planRestore: progresso em outra parte", function()
    local plan = Core.planRestore(pub_parts, pub_parts.files[2], {
        fileId = "c2", locator = { type = "page", progression = 0.58, page = 10, pages = 48 },
    })
    t.eq(plan.kind, "other_part")
    t.eq(plan.file.id, "c2")
end)

t.test("planRestore: do EPUB para o PDF em partes usa a fração", function()
    local plan = Core.planRestore(pub_parts, pub_parts.files[2], {
        fileId = "e", locator = { type = "epub", progression = 0.99, href = "x.xhtml", chapterProgression = 0.5 },
    })
    t.eq(plan.kind, "other_part")
    t.eq(plan.file.id, "c3")
end)

t.test("planRestore: EPUB mesmo arquivo", function()
    local f = { id = "e", mediaType = Core.EPUB }
    local plan = Core.planRestore({ id = "p", files = { f } }, f, {
        fileId = "e", locator = { type = "epub", progression = 0.37, href = "OEBPS/c7.xhtml", chapterProgression = 0.42 },
    })
    t.eq(plan.kind, "exact")
    t.eq(plan.href, "OEBPS/c7.xhtml")
    t.eq(plan.chapterProgression, 0.42)
end)

local container = [[<?xml version="1.0"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>]]

local opf = [[<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item href="Text/cap%2001.xhtml" id="c1" media-type="application/xhtml+xml"/>
    <item id='c2' href='Text/cap02.xhtml' media-type='application/xhtml+xml'/>
    <item id="capa" href="../capa.xhtml" media-type="application/xhtml+xml"/>
    <item id="css" href="Styles/a.css" media-type="text/css"/>
  </manifest>
  <spine toc="ncx">
    <itemref idref="capa" linear="no"/>
    <itemref idref="c1"/>
    <itemref idref="faltando"/>
    <itemref idref="c2"/>
  </spine>
</package>]]

t.test("lê o spine do OPF com caminhos a partir da raiz do ZIP", function()
    local path = Core.opfPathFromContainer(container)
    t.eq(path, "OEBPS/content.opf")
    local spine = Core.spineFromOpf(opf, path)
    t.eq(#spine, 3)
    t.eq(spine[1], "capa.xhtml")
    t.eq(spine[2], "OEBPS/Text/cap 01.xhtml")
    t.eq(spine[3], "OEBPS/Text/cap02.xhtml")
end)

t.test("OPF com prefixo de namespace", function()
    local nsopf = opf:gsub("<(/?)(%a+)", "<%1opf:%2"):gsub("<opf:%?xml", "<?xml")
    local spine = Core.spineFromOpf(nsopf, "content.opf")
    t.eq(#spine, 3)
    t.eq(spine[3], "Text/cap02.xhtml")
end)

t.test("xpointer -> capítulo e busca de href", function()
    t.eq(Core.fragmentIndex("/body/DocFragment[12]/body/div/p[3]/text().42"), 12)
    t.eq(Core.fragmentIndex("/body/p"), nil)
    local spine = { "capa.xhtml", "OEBPS/Text/cap 01.xhtml", "OEBPS/Text/cap02.xhtml" }
    t.eq(Core.spineIndexOf(spine, "OEBPS/Text/cap%2001.xhtml#x"), 2)
    t.eq(Core.spineIndexOf(spine, "./OEBPS/Text/cap02.xhtml"), 3)
    t.eq(Core.spineIndexOf(spine, "outra/raiz/cap02.xhtml"), 3)
    t.eq(Core.spineIndexOf(spine, "nada.xhtml"), nil)
end)

t.test("localizadores seguem a SPEC 6.2", function()
    local l = Core.pageLocator(0.18103, 42, 232)
    t.eq(l.type, "page"); t.eq(l.progression, 0.181); t.eq(l.page, 42); t.eq(l.pages, 232)
    local e = Core.epubLocator(0.37211, "OEBPS/c7.xhtml", 1.2)
    t.eq(e.chapterProgression, 1); t.eq(e.progression, 0.3721); t.eq(e.text, nil)
    t.ok(Core.sameLocator(e, { type = "epub", href = "OEBPS/c7.xhtml", chapterProgression = 0.998 }))
    t.ok(not Core.sameLocator(l, { type = "page", page = 43, pages = 232 }))
end)

t.test("resolveHref junta api e caminho relativo", function()
    t.eq(Core.resolveHref("http://x:8080/api/v0/", "/catalog/recent?cursor=a"), "http://x:8080/api/v0/catalog/recent?cursor=a")
    t.eq(Core.resolveHref("http://x/api/v0", "files/f1"), "http://x/api/v0/files/f1")
    t.eq(Core.resolveHref("http://x/api/v0", "https://cdn/f"), "https://cdn/f")
end)

t.done()
