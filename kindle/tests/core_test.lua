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

t.test("versão e capacidades (SPEC 2.1)", function()
    t.eq(Core.versionStatus("0.2"), "ok")
    t.eq(Core.versionStatus("0.1"), "ok")
    t.eq(Core.versionStatus("0.3"), "newer")
    t.eq(Core.versionStatus("1.0"), "incompatible")
    t.ok(Core.hasFeature({ "search", "annotations" }, "annotations"))
    t.ok(not Core.hasFeature(nil, "series"))
end)

t.test("query de busca com filtros repetidos e acentos", function()
    local qs = Core.queryString(Core.searchParams{
        q = "São Paulo", formats = { Core.CBZ, Core.CBR }, languages = { "pt" },
        identifiers = { "isbn:9788573517897" }, sort = "series", authors = {},
    })
    t.eq(qs, "q=S%C3%A3o%20Paulo&language=pt&format=application%2Fvnd.comicbook%2Bzip"
        .. "&format=application%2Fvnd.comicbook-rar&identifier=isbn%3A9788573517897&sort=series")
    t.eq(Core.queryString(Core.searchParams{ q = "  " }), "")
    local l = Core.splitList("pt, en;es")
    t.eq(#l, 3); t.eq(l[3], "es")
end)

t.test("séries: resumo, ordem dos volumes e próximo volume", function()
    t.eq(Core.seriesSummary{ status = "ongoing", publicationCount = 41, totalVolumes = 42 }, "em andamento · 41 de 42 volumes")
    t.eq(Core.seriesSummary{ publicationCount = 1 }, "1 volume")
    local vols = Core.sortVolumes{
        { id = "c", title = "Sem número" },
        { id = "b", title = "B", series = { position = 10 } },
        { id = "a", title = "A", series = { position = 2 } },
        { id = "d", title = "D", series = { position = 10.5 } },
    }
    t.eq(vols[1].id, "a"); t.eq(vols[2].id, "b"); t.eq(vols[3].id, "d"); t.eq(vols[4].id, "c")
    t.eq(Core.nextVolume(vols, "b").id, "d")
    t.eq(Core.nextVolume(vols, "c"), nil)
end)

t.test("identificadores viram linhas com link; esquema desconhecido some", function()
    local lines = Core.identifierLines{
        { scheme = "isbn", value = "9788573517897" },
        { scheme = "anilist", value = "30002" },
        { scheme = "x-calibre", value = "12" },
    }
    t.eq(#lines, 2)
    t.eq(lines[1], "ISBN: 9788573517897")
    t.eq(lines[2], "AniList: 30002\n  https://anilist.co/manga/30002")
end)

t.test("uuid v7 válido para o servidor", function()
    local seq = { 1, 2, 3 }
    local i = 0
    local id = Core.uuid7(1733398803120, function(a, b) i = i + 1; return a + (seq[(i % 3) + 1] % (b - a + 1)) end)
    t.ok(id:match("^%x%x%x%x%x%x%x%x%-%x%x%x%x%-7%x%x%x%-[89ab]%x%x%x%-%x%x%x%x%x%x%x%x%x%x%x%x$"), id)
    t.eq(id:sub(1, 13), "0193969e-b2b0")
    t.ok(Core.uuid7() ~= Core.uuid7())
end)

t.test("datas locais do KOReader ida e volta", function()
    local e = Core.parseLocalDatetime("2026-12-05 11:40:03")
    t.eq(Core.formatLocalDatetime(e), "2026-12-05 11:40:03")
    t.eq(Core.parseLocalDatetime("x"), nil)
end)

t.test("cores e estilos entre KOReader e PDSL", function()
    t.eq(Core.colorToPdsl("red"), "pink"); t.eq(Core.colorToPdsl("cyan"), "blue"); t.eq(Core.colorToPdsl(nil), nil)
    t.eq(Core.colorFromPdsl("pink"), "red"); t.eq(Core.colorFromPdsl("cor-nova"), "yellow")
    t.eq(Core.drawerToStyle("underscore"), "underline"); t.eq(Core.drawerToStyle("invert"), "highlight")
    t.eq(Core.styleToDrawer("strikeout"), "strikeout"); t.eq(Core.styleToDrawer("outro"), "lighten")
end)

t.test("regiões de destaque normalizadas ficam entre 0 e 1", function()
    local r = Core.normalizeRects({ { x = 61.2, y = 237.6, w = 465.12, h = 27.72 }, { x = 600, y = 780, w = 50, h = 30 } }, 612, 792)
    t.eq(#r, 2)
    t.eq(r[1].x, 0.1); t.eq(r[1].y, 0.3)
    t.ok(r[2].x + r[2].w <= 1 and r[2].y + r[2].h <= 1)
    local back = Core.denormalizeRects({ r[1] }, 612, 792)
    t.ok(math.abs(back[1].x - 61.2) < 0.1 and math.abs(back[1].w - 465.12) < 0.1)
    t.eq(#Core.normalizeRects({ { x = 1, y = 1, w = 0, h = 2 } }, 10, 10), 0)
end)

t.test("corte UTF-8 não quebra caracteres", function()
    t.eq(Core.utf8Cut("ação", 2), "aç")
    t.eq(Core.utf8Cut("ação", 2, true), "ão")
    t.eq(Core.utf8Cut("abc", 5), "abc")
end)

t.test("tipo e assinatura de anotação do KOReader", function()
    t.eq(Core.annotationKind{ drawer = "lighten" }, "highlight")
    t.eq(Core.annotationKind{ page = 3 }, "bookmark")
    t.eq(Core.annotationKind{ page = 3, note = "x", pdsl_kind = "note" }, "note")
    t.eq(Core.annotationKind{ page = 3, note = " ", pdsl_kind = "note" }, "bookmark")
    local a = { drawer = "lighten", pos0 = { page = 2, x = 1, y = 2 }, pos1 = { page = 2, x = 5, y = 2 }, text = "oi" }
    local sig = Core.annotationSignature(a)
    a.note = "nova"
    t.ok(Core.annotationSignature(a) ~= sig)
end)

t.test("texto de partes novas", function()
    local function np(i) return { part = { index = i, number = i } } end
    t.eq(Core.partsText{ np(4) }, "capítulo 4")
    t.eq(Core.partsText{ np(5), np(4), np(6), np(7) }, "capítulos 4 a 7")
    t.eq(Core.partsText{ np(4), np(6), np(9) }, "capítulos 4, 6 e 9")
end)

t.test("avisos seguem a SPEC 8.7", function()
    local berserk = { id = "p1", title = "Berserk", series = { id = "s1", name = "Berserk", position = 1 } }
    local changes = {
        { id = "c1", type = "publication.updated", publication = berserk, fields = { "files" },
          newParts = { { fileId = "f4", part = { index = 4, number = 4 } } } },
        { id = "c2", type = "publication.updated", publication = berserk, fields = { "files" },
          newParts = { { fileId = "f5", part = { index = 5, number = 5 } } } },
        { id = "c3", type = "publication.added", publication = { id = "p42", title = "Berserk 42", series = { id = "s1", name = "Berserk", position = 42 } } },
        { id = "c4", type = "publication.added", publication = { id = "p9", title = "Outro livro" } },
        { id = "c5", type = "publication.updated", publication = { id = "p2", title = "Não lido" },
          newParts = { { fileId = "x", part = { index = 2 } } } },
        { id = "c6", type = "publication.updated", publication = berserk, fields = { "metadata" } },
        { id = "c7", type = "publication.removed", publicationId = "p1" },
    }
    local ctx = { reading = { p1 = true }, series = { s1 = true }, prefs = {} }
    local notes = Core.notificationsFor(changes, ctx)
    t.eq(#notes, 2)
    t.eq(notes[1].text, "Berserk: capítulos 4 a 5 disponíveis")
    t.eq(notes[1].fileId, "f4")
    t.eq(notes[2].text, "Novo volume de Berserk: volume 42")
    ctx.prefs = { others = true, new_parts = false }
    notes = Core.notificationsFor(changes, ctx)
    t.eq(#notes, 2)
    t.eq(notes[1].text, "Novo volume de Berserk: volume 42")
    t.eq(notes[2].text, "Novo livro: Outro livro")
end)


t.test("metadados locais no formato do KOReader", function()
    local pub = {
        title = "Berserk", subtitle = "Volume 1",
        authors = { { name = "Kentaro Miura" }, { name = " Kouji Mori " } },
        series = { id = "s", name = "Berserk", position = 1 },
        language = "pt-BR", subjects = { "Mangá", "", "Fantasia" }, description = "  ",
    }
    local p = Core.localProps(pub, { id = "f" })
    t.eq(p.title, "Berserk - Volume 1")
    t.eq(p.authors, "Kentaro Miura\nKouji Mori")
    t.eq(p.series, "Berserk")
    t.eq(p.series_index, 1)
    t.eq(p.language, "pt-BR")
    t.eq(p.keywords, "Mangá\nFantasia")
    t.eq(p.description, nil)
end)

t.test("parte sem série vira volume da publicação", function()
    local pub = { title = "One-Shot", authors = {} }
    local p = Core.localProps(pub, { part = { index = 3, title = "Capítulo 3" } })
    t.eq(p.title, "One-Shot - Capítulo 3")
    t.eq(p.series, "One-Shot")
    t.eq(p.series_index, 3)
    t.eq(p.authors, nil)
    t.eq(Core.localProps(pub, { part = { index = 2 } }).title, "One-Shot - #2")
end)

t.test("metadados editados à mão não são sobrescritos", function()
    local fresh = { title = "Novo", authors = "A", series = "S", series_index = 2 }
    -- primeira gravação, sem arquivo
    local out, changed = Core.mergeLocalProps(nil, nil, fresh)
    t.ok(changed)
    t.eq(out.title, "Novo")
    t.eq(out.series_index, 2)
    -- a pessoa mudou o título e apagou a série; o servidor mudou autores
    local written = { title = "Velho", authors = "A", series = "S", series_index = 1 }
    local current = { title = "Meu título", authors = "A", series_index = 1 }
    out, changed = Core.mergeLocalProps(current, written, { title = "Novo", authors = "B", series = "S", series_index = 2 })
    t.ok(changed)
    t.eq(out.title, "Meu título")
    t.eq(out.authors, "B")
    t.eq(out.series, nil)
    t.eq(out.series_index, 2)
    -- arquivo de outra origem: só preenche o que está vazio
    out = Core.mergeLocalProps({ title = "Do Calibre" }, nil, fresh)
    t.eq(out.title, "Do Calibre")
    t.eq(out.authors, "A")
    -- nada novo
    local _, again = Core.mergeLocalProps(fresh, fresh, fresh)
    t.ok(not again)
end)

t.test("extensão da capa pelos primeiros bytes", function()
    t.eq(Core.imageExtension("\255\216\255\224xxxx"), "jpg")
    t.eq(Core.imageExtension("\137PNG\r\n\26\n...."), "png")
    t.eq(Core.imageExtension("RIFF\0\0\0\0WEBPVP8 "), "webp")
    t.eq(Core.imageExtension("<html>"), nil)
    t.eq(Core.imageExtension(nil), nil)
end)

t.test("download automático: formato, partes e o que já foi baixado", function()
    local pub = { id = "p", files = {
        { id = "pdf", mediaType = Core.PDF },
        { id = "c2", mediaType = Core.CBZ, part = { index = 2 } },
        { id = "c1", mediaType = Core.CBZ, part = { index = 1 } },
    } }
    local files = Core.autoFiles(pub)
    t.eq(#files, 2)
    t.eq(files[1].id, "c1")
    t.eq(files[2].id, "c2")
    -- Já tem o PDF: fica no PDF.
    files = Core.autoFiles(pub, function(id) return id == "pdf" end)
    t.eq(#files, 1)
    t.eq(files[1].id, "pdf")
    t.eq(Core.autoFiles({ files = { { id = "e", mediaType = Core.EPUB }, { id = "x", mediaType = Core.PDF } } })[1].id, "e")
end)

t.test("download automático: fila de toda a biblioteca ou só dos novos", function()
    local pubs = {
        { id = "novo", addedAt = "2026-12-06T10:00:00Z", files = { { id = "n1", mediaType = Core.EPUB } } },
        { id = "velho", addedAt = "2026-11-01T10:00:00Z", files = { { id = "v1", mediaType = Core.EPUB } } },
        { id = "baixado", addedAt = "2026-11-01T10:00:00Z", files = { { id = "b1", mediaType = Core.CBZ, part = { index = 1 } },
                                                                    { id = "b2", mediaType = Core.CBZ, part = { index = 2 } } } },
        { id = "completo", addedAt = "2026-11-01T10:00:00Z", files = { { id = "k1", mediaType = Core.PDF } } },
        { id = "sem-lista", addedAt = "2026-11-01T10:00:00Z" },
    }
    local handled = function(id) return id == "b1" or id == "k1" end
    local all = Core.autoQueue(pubs, { mode = "all", handled = handled })
    t.eq(table.concat(all, ","), "novo,velho,baixado,sem-lista")
    -- Só novos: o adicionado depois de ligar e a parte nova do que já foi baixado.
    local new = Core.autoQueue(pubs, { mode = "new", since = "2026-12-01T00:00:00Z", handled = handled })
    t.eq(table.concat(new, ","), "novo,baixado")
end)

t.test("espaço livre para o download", function()
    local MB = 1024 * 1024
    t.ok(Core.fitsOnDisk(1000 * MB, 100 * MB, 300 * MB))
    t.ok(not Core.fitsOnDisk(350 * MB, 100 * MB, 300 * MB))
    t.ok(Core.fitsOnDisk(nil, 100 * MB, 300 * MB))
end)

t.done()
