--[[--
Regras puras do cliente PDSL: datas, localizadores, sequências de partes e
leitura do OPF de um EPUB. Não depende do KOReader, para poder ser testado
fora do aparelho (ver kindle/tests).

@module pdslcore
]]

local Core = {}

-- ------------------------------------------------------------------ Datas

-- Dias desde 1970-01-01 para uma data do calendário gregoriano.
local function daysFromCivil(y, m, d)
    if m <= 2 then y = y - 1 end
    local era = math.floor(y / 400)
    local yoe = y - era * 400
    local mp = (m + 9) % 12
    local doy = math.floor((153 * mp + 2) / 5) + d - 1
    local doe = yoe * 365 + math.floor(yoe / 4) - math.floor(yoe / 100) + doy
    return era * 146097 + doe - 719468
end

--- Converte RFC 3339 em segundos desde a época (com fração). nil se inválido.
function Core.parseTime(s)
    if type(s) ~= "string" then return nil end
    local y, mo, d, h, mi, sec, rest = s:match("^(%d%d%d%d)%-(%d%d)%-(%d%d)[Tt ](%d%d):(%d%d):(%d%d)(.*)$")
    if not y then return nil end
    local frac = 0
    local f = rest:match("^%.(%d+)")
    if f then
        frac = tonumber("0." .. f)
        rest = rest:sub(#f + 2)
    end
    local offset = 0
    if rest ~= "Z" and rest ~= "z" then
        local sign, oh, om = rest:match("^([%+%-])(%d%d):?(%d%d)$")
        if not sign then return nil end
        offset = (tonumber(oh) * 3600 + tonumber(om) * 60) * (sign == "+" and 1 or -1)
    end
    local days = daysFromCivil(tonumber(y), tonumber(mo), tonumber(d))
    return days * 86400 + tonumber(h) * 3600 + tonumber(mi) * 60 + tonumber(sec) + frac - offset
end

--- Formata segundos desde a época como RFC 3339 UTC com milissegundos.
function Core.formatTime(t)
    local whole = math.floor(t)
    local ms = math.floor((t - whole) * 1000 + 0.5)
    if ms >= 1000 then whole, ms = whole + 1, 0 end
    return os.date("!%Y-%m-%dT%H:%M:%S", whole) .. string.format(".%03dZ", ms)
end

--- true se o instante `a` (RFC 3339) é estritamente mais novo que `b`.
function Core.isNewer(a, b)
    local ta, tb = Core.parseTime(a), Core.parseTime(b)
    if not ta then return false end
    if not tb then return true end
    return ta > tb
end

-- ------------------------------------------------------------------ Números

function Core.round4(x)
    if not x or x ~= x then return 0 end
    return math.floor(x * 10000 + 0.5) / 10000
end

function Core.clamp01(x)
    if not x or x ~= x then return 0 end
    if x < 0 then return 0 end
    if x > 1 then return 1 end
    return x
end

-- ------------------------------------------------------------------ Formatos

Core.EPUB = "application/epub+zip"
Core.PDF = "application/pdf"
Core.CBZ = "application/vnd.comicbook+zip"
Core.CBR = "application/vnd.comicbook-rar"

local EXT = {
    [Core.EPUB] = "epub",
    [Core.PDF] = "pdf",
    [Core.CBZ] = "cbz",
    [Core.CBR] = "cbr",
}

local LABEL = {
    [Core.EPUB] = "EPUB",
    [Core.PDF] = "PDF",
    [Core.CBZ] = "CBZ",
    [Core.CBR] = "CBR",
}

function Core.extension(media_type)
    return EXT[media_type]
end

function Core.formatLabel(media_type)
    return LABEL[media_type] or media_type or "?"
end

function Core.isSupported(media_type)
    return EXT[media_type] ~= nil
end

function Core.isPaged(media_type)
    return media_type == Core.PDF or media_type == Core.CBZ or media_type == Core.CBR
end

-- ------------------------------------------------------------------ Partes (SPEC 4.5, forma B)

local function findFile(publication, file_id)
    for _, f in ipairs(publication.files or {}) do
        if f.id == file_id then return f end
    end
end
Core.findFile = findFile

--- Arquivos lidos em sequência com `file`: as partes do mesmo mediaType em
--- ordem de part.index, ou apenas o próprio arquivo.
function Core.sequenceOf(publication, file)
    if not file.part then return { file } end
    local seq = {}
    for _, f in ipairs(publication.files or {}) do
        if f.part and f.mediaType == file.mediaType then
            table.insert(seq, f)
        end
    end
    table.sort(seq, function(a, b) return (a.part.index or 0) < (b.part.index or 0) end)
    return seq
end

--- Fração global de uma página (SPEC 6.2). A página visível conta como lida
--- (pág. 42 de 232 = 0,181), igual ao app Android.
function Core.pageProgression(sequence, file_id, page, page_counts)
    page_counts = page_counts or {}
    local total, before, found = 0, 0, false
    for _, f in ipairs(sequence) do
        local n = page_counts[f.id] or f.pages or 0
        if f.id == file_id then
            found = true
            before = total
        end
        total = total + n
    end
    if total <= 0 or not found then return 0 end
    return Core.clamp01((before + page) / total)
end

--- Inverso de pageProgression: de uma fração global para {file, page}.
function Core.positionFor(sequence, progression, page_counts)
    page_counts = page_counts or {}
    local counts, total = {}, 0
    for i, f in ipairs(sequence) do
        counts[i] = page_counts[f.id] or f.pages or 0
        total = total + counts[i]
    end
    if total <= 0 then return { file = sequence[1], page = 1 } end
    local global_page = math.ceil(Core.clamp01(progression) * total)
    if global_page < 1 then global_page = 1 end
    if global_page > total then global_page = total end
    local remaining = global_page
    for i, c in ipairs(counts) do
        if remaining <= c then
            return { file = sequence[i], page = math.max(remaining, 1) }
        end
        remaining = remaining - c
    end
    return { file = sequence[#sequence], page = math.max(counts[#counts], 1) }
end

-- ------------------------------------------------------------------ Localizadores (SPEC 6.2)

function Core.pageLocator(progression, page, pages)
    return {
        type = "page",
        progression = Core.round4(Core.clamp01(progression)),
        page = page,
        pages = pages,
    }
end

function Core.epubLocator(progression, href, chapter_progression, text)
    local loc = {
        type = "epub",
        progression = Core.round4(Core.clamp01(progression)),
        href = href,
        chapterProgression = Core.round4(Core.clamp01(chapter_progression)),
    }
    if text and text.highlight and text.highlight ~= "" then
        loc.text = text
    end
    return loc
end

--- true se dois localizadores apontam para a mesma posição (para não reenviar).
function Core.sameLocator(a, b)
    if type(a) ~= "table" or type(b) ~= "table" or a.type ~= b.type then return false end
    if a.type == "page" then
        return a.page == b.page and a.pages == b.pages
    end
    return Core.normalizeHref(a.href) == Core.normalizeHref(b.href)
        and math.abs((a.chapterProgression or 0) - (b.chapterProgression or 0)) < 0.005
end

--[[--
Decide como aplicar um progresso salvo ao arquivo aberto (SPEC 6.7).

@param publication objeto da publicação (com files)
@param open_file arquivo aberto agora
@param progress progresso vindo do servidor
@param page_counts total real de páginas por fileId, quando conhecido
@return tabela { kind = "exact"|"other_part"|"approx"|"none", ... }
]]
function Core.planRestore(publication, open_file, progress, page_counts)
    if not progress or not progress.locator then return { kind = "none" } end
    local loc = progress.locator
    page_counts = page_counts or {}

    if progress.fileId == open_file.id then
        local same = not progress.fileSha256 or not open_file.sha256 or progress.fileSha256 == open_file.sha256
        if loc.type == "page" then
            local local_pages = page_counts[open_file.id] or open_file.pages
            -- Arquivo substituído ou contagem de páginas diferente: só a fração.
            if not loc.page or (local_pages and loc.page > local_pages)
                or (not same and loc.pages and local_pages and loc.pages ~= local_pages) then
                return Core.approxIn(publication, open_file, loc.progression, page_counts)
            end
            return { kind = "exact", file = open_file, page = loc.page }
        elseif loc.type == "epub" then
            return { kind = "exact", file = open_file, href = loc.href,
                     chapterProgression = loc.chapterProgression, progression = loc.progression }
        end
        return Core.approxIn(publication, open_file, loc.progression, page_counts)
    end

    local saved = findFile(publication, progress.fileId)
    if saved and saved.part and open_file.part and saved.mediaType == open_file.mediaType then
        return { kind = "other_part", file = saved, page = loc.page, progression = loc.progression }
    end
    return Core.approxIn(publication, open_file, loc.progression, page_counts)
end

--- Posição aproximada a partir só da fração global.
function Core.approxIn(publication, open_file, progression, page_counts)
    progression = Core.clamp01(progression or 0)
    if Core.isPaged(open_file.mediaType) then
        local seq = Core.sequenceOf(publication, open_file)
        local pos = Core.positionFor(seq, progression, page_counts)
        if pos.file.id ~= open_file.id then
            return { kind = "other_part", file = pos.file, page = pos.page, progression = progression }
        end
        return { kind = "approx", file = open_file, page = pos.page, progression = progression }
    end
    return { kind = "approx", file = open_file, progression = progression }
end

-- ------------------------------------------------------------------ EPUB

local function urlDecode(s)
    return (s:gsub("%%(%x%x)", function(h) return string.char(tonumber(h, 16)) end))
end

--- Junta e normaliza caminhos dentro do ZIP ("OEBPS/../x" -> "x").
function Core.joinPath(base_dir, rel)
    local path = (base_dir ~= "" and (base_dir .. "/") or "") .. rel
    local parts = {}
    for seg in path:gmatch("[^/]+") do
        if seg == ".." then
            if #parts > 0 then table.remove(parts) end
        elseif seg ~= "." then
            table.insert(parts, seg)
        end
    end
    return table.concat(parts, "/")
end

--- Normaliza um href para comparação: sem fragmento, decodificado, sem "./".
function Core.normalizeHref(href)
    if not href then return nil end
    href = href:gsub("#.*$", ""):gsub("%?.*$", "")
    return Core.joinPath("", urlDecode(href))
end

local function attr(tag, name)
    local v = tag:match("[%s:]" .. name .. "%s*=%s*\"([^\"]*)\"")
        or tag:match("[%s:]" .. name .. "%s*=%s*'([^']*)'")
    return v
end

local function unescapeXml(s)
    if not s then return s end
    return (s:gsub("&lt;", "<"):gsub("&gt;", ">"):gsub("&quot;", "\""):gsub("&apos;", "'"):gsub("&amp;", "&"))
end

--- Caminho do OPF a partir do META-INF/container.xml.
function Core.opfPathFromContainer(xml)
    if not xml then return nil end
    for tag in xml:gmatch("<[%w:]*rootfile%s[^>]*>") do
        local mt = attr(tag, "media%-type")
        local p = attr(tag, "full%-path")
        if p and (not mt or mt == "application/oebps-package+xml") then
            return unescapeXml(p)
        end
    end
end

--[[--
Lista os hrefs (caminho a partir da raiz do ZIP) dos itens do spine, na ordem.
O crengine cria um <DocFragment> por itemref cujo idref existe no manifesto,
então DocFragment[i] corresponde a spine[i].
]]
function Core.spineFromOpf(xml, opf_path)
    if not xml then return nil end
    local base_dir = opf_path and opf_path:match("^(.*)/[^/]*$") or ""
    local manifest = {}
    for tag in xml:gmatch("<[%w]*:?item%s[^>]*>") do
        local id = attr(tag, "id")
        local href = attr(tag, "href")
        if id and href then
            manifest[id] = Core.joinPath(base_dir, urlDecode(unescapeXml(href)))
        end
    end
    local spine_xml = xml:match("<[%w]*:?spine[%s>].-</[%w]*:?spine>") or ""
    local spine = {}
    for tag in spine_xml:gmatch("<[%w]*:?itemref%s[^>]*>") do
        local idref = attr(tag, "idref")
        if idref and manifest[idref] then
            table.insert(spine, manifest[idref])
        end
    end
    return spine
end

--- Índice (1..n) do DocFragment num xpointer do crengine.
function Core.fragmentIndex(xpointer)
    if type(xpointer) ~= "string" then return nil end
    local n = xpointer:match("^/body/DocFragment%[(%d+)%]")
    return n and tonumber(n)
end

--- Procura um href no spine (comparação normalizada).
function Core.spineIndexOf(spine, href)
    local want = Core.normalizeHref(href)
    if not want then return nil end
    for i, h in ipairs(spine or {}) do
        if Core.normalizeHref(h) == want then return i end
    end
    -- Último recurso: mesmo nome de arquivo (caso o servidor/cliente use outra raiz).
    local base = want:match("([^/]+)$")
    for i, h in ipairs(spine or {}) do
        if h:match("([^/]+)$") == base then return i end
    end
end

-- ------------------------------------------------------------------ Versão (SPEC 2.1)

--- Devolve major, minor de "0.2". nil se inválido.
function Core.parseVersion(v)
    local major, minor = tostring(v or ""):match("^(%d+)%.(%d+)")
    if not major then return nil end
    return tonumber(major), tonumber(minor)
end

Core.KNOWN_MAJOR, Core.KNOWN_MINOR = 0, 2

--- "ok", "newer" (mesmo major, minor maior que o conhecido) ou "incompatible".
function Core.versionStatus(v)
    local major, minor = Core.parseVersion(v)
    if not major or major ~= Core.KNOWN_MAJOR then return "incompatible" end
    if minor > Core.KNOWN_MINOR then return "newer" end
    return "ok"
end

function Core.hasFeature(features, name)
    for __, f in ipairs(features or {}) do
        if f == name then return true end
    end
    return false
end

-- ------------------------------------------------------------------ Busca (SPEC 4.3)

local function urlEncode(s)
    return (tostring(s):gsub("([^%w%-_%.~])", function(c) return string.format("%%%02X", c:byte()) end))
end
Core.urlEncode = urlEncode

--[[--
Monta a query string a partir de uma lista de pares {nome, valor}, mantendo a
ordem e as repetições (filtros repetíveis funcionam como OU). Valores vazios
são omitidos.
]]
function Core.queryString(pairs_list)
    local parts = {}
    for __, kv in ipairs(pairs_list) do
        local v = kv[2]
        if v ~= nil and tostring(v) ~= "" then
            parts[#parts + 1] = urlEncode(kv[1]) .. "=" .. urlEncode(v)
        end
    end
    return table.concat(parts, "&")
end

--- Pares da busca a partir do estado da tela de filtros.
function Core.searchParams(f)
    local p = {}
    if f.q and f.q:match("%S") then p[#p + 1] = { "q", f.q } end
    for __, a in ipairs(f.authors or {}) do p[#p + 1] = { "author", a } end
    for __, id in ipairs(f.seriesIds or {}) do p[#p + 1] = { "seriesId", id } end
    for __, l in ipairs(f.languages or {}) do p[#p + 1] = { "language", l } end
    for __, m in ipairs(f.formats or {}) do p[#p + 1] = { "format", m } end
    for __, i in ipairs(f.identifiers or {}) do p[#p + 1] = { "identifier", i } end
    if f.sort and f.sort ~= "" then p[#p + 1] = { "sort", f.sort } end
    return p
end

--- Divide "pt, en" ou "isbn:1 anilist:2" em lista, sem vazios.
function Core.splitList(s)
    local out = {}
    for item in tostring(s or ""):gmatch("[^,;%s]+") do out[#out + 1] = item end
    return out
end

Core.SORT_LABELS = {
    relevance = "relevância", title = "título", added = "mais novos", published = "publicação", series = "série",
}

-- ------------------------------------------------------------------ Séries e identificadores (SPEC 4.9, 4.10)

Core.SERIES_STATUS = {
    ongoing = "em andamento", completed = "concluída", hiatus = "em pausa", cancelled = "cancelada",
}

--- Resumo de uma série: "em andamento · 41 de 42 volumes".
function Core.seriesSummary(series)
    local parts = {}
    local st = series.status and Core.SERIES_STATUS[series.status]
    if st then parts[#parts + 1] = st end
    local n = series.publicationCount
    if n and series.totalVolumes then
        parts[#parts + 1] = string.format("%d de %d volumes", n, series.totalVolumes)
    elseif n then
        parts[#parts + 1] = string.format("%d volume%s", n, n == 1 and "" or "s")
    end
    return table.concat(parts, " · ")
end

local IDENTIFIERS = {
    isbn = { "ISBN" },
    issn = { "ISSN" },
    asin = { "ASIN", "https://www.amazon.com/dp/%s" },
    doi = { "DOI", "https://doi.org/%s" },
    openlibrary = { "Open Library", "https://openlibrary.org/books/%s" },
    ["google-books"] = { "Google Books", "https://books.google.com/books?id=%s" },
    goodreads = { "Goodreads", "https://www.goodreads.com/book/show/%s" },
    anilist = { "AniList", "https://anilist.co/manga/%s" },
    myanimelist = { "MyAnimeList", "https://myanimelist.net/manga/%s" },
    mangadex = { "MangaDex", "https://mangadex.org/title/%s" },
    mangaupdates = { "MangaUpdates" },
    kitsu = { "Kitsu", "https://kitsu.app/manga/%s" },
    comicvine = { "Comic Vine", "https://comicvine.gamespot.com/x/%s/" },
}

--- Linhas legíveis dos identificadores; esquemas desconhecidos são ignorados.
function Core.identifierLines(identifiers)
    local lines = {}
    for __, id in ipairs(identifiers or {}) do
        local info = id.scheme and IDENTIFIERS[id.scheme]
        if info and id.value then
            local line = info[1] .. ": " .. id.value
            if info[2] then line = line .. "\n  " .. string.format(info[2], id.value) end
            lines[#lines + 1] = line
        end
    end
    return lines
end

--- Volumes de uma série na ordem da SPEC 4.9 (posição, sem posição no fim).
function Core.sortVolumes(pubs)
    local function pos(p) return p.series and tonumber(p.series.position) end
    table.sort(pubs, function(a, b)
        local pa, pb = pos(a), pos(b)
        if pa and pb and pa ~= pb then return pa < pb end
        if (pa == nil) ~= (pb == nil) then return pa ~= nil end
        if (a.title or "") ~= (b.title or "") then return (a.title or "") < (b.title or "") end
        return (a.id or "") < (b.id or "")
    end)
    return pubs
end

--- Próximo volume depois de `pub_id` numa lista já ordenada.
function Core.nextVolume(pubs, pub_id)
    for i, p in ipairs(pubs) do
        if p.id == pub_id then return pubs[i + 1] end
    end
end

-- ------------------------------------------------------------------ Anotações (SPEC 7)

--- UUID versão 7 em minúsculas (48 bits de milissegundos + aleatório).
-- O LuaJIT começa sempre com a mesma semente: sem isto, dois aparelhos (ou dois
-- inícios do KOReader no mesmo segundo) gerariam os mesmos ids.
local seeded = false
local function nowMs()
    local ok, socket = pcall(require, "socket")
    if ok and socket and socket.gettime then return math.floor(socket.gettime() * 1000) end
    return math.floor(os.time() * 1000)
end
local function seedOnce()
    if seeded then return end
    seeded = true
    local seed = nowMs() + math.floor(os.clock() * 1e6)
    local f = io.open("/dev/urandom", "rb")
    if f then
        local b = f:read(4) or ""
        f:close()
        for i = 1, #b do seed = seed * 256 + b:byte(i) end
    end
    math.randomseed(seed % 2147483647)
end

function Core.uuid7(now_ms, rand)
    if not rand then seedOnce() end
    rand = rand or math.random
    now_ms = now_ms or nowMs()
    local hex = string.format("%012x", now_ms)
    local function r(n)
        local t = {}
        for i = 1, n do t[i] = string.format("%x", rand(0, 15)) end
        return table.concat(t)
    end
    local variant = string.format("%x", 8 + rand(0, 3))
    return hex:sub(1, 8) .. "-" .. hex:sub(9, 12) .. "-7" .. r(3) .. "-" .. variant .. r(3) .. "-" .. r(12)
end

--- "2026-12-05 11:40:03" (hora local do KOReader) -> segundos desde a época.
function Core.parseLocalDatetime(s)
    local y, mo, d, h, mi, sec = tostring(s or ""):match("^(%d+)%-(%d+)%-(%d+) (%d+):(%d+):(%d+)")
    if not y then return nil end
    return os.time{ year = tonumber(y), month = tonumber(mo), day = tonumber(d),
                    hour = tonumber(h), min = tonumber(mi), sec = tonumber(sec) }
end

--- Segundos desde a época -> "2026-12-05 11:40:03" na hora local.
function Core.formatLocalDatetime(t)
    return os.date("%Y-%m-%d %H:%M:%S", math.floor(t))
end

-- Cores do KOReader <-> cores do PDSL (7.2).
local TO_PDSL_COLOR = {
    yellow = "yellow", red = "pink", orange = "orange", green = "green", olive = "green",
    cyan = "blue", blue = "blue", purple = "purple", gray = "yellow",
}
local FROM_PDSL_COLOR = {
    yellow = "yellow", green = "green", blue = "blue", pink = "red", purple = "purple", orange = "orange",
}
function Core.colorToPdsl(c) return c and TO_PDSL_COLOR[c] or nil end
function Core.colorFromPdsl(c) return FROM_PDSL_COLOR[c or "yellow"] or "yellow" end

local TO_STYLE = { lighten = "highlight", invert = "highlight", underscore = "underline", strikeout = "strikeout" }
local FROM_STYLE = { highlight = "lighten", underline = "underscore", strikeout = "strikeout" }
function Core.drawerToStyle(d) return TO_STYLE[d or "lighten"] or "highlight" end
function Core.styleToDrawer(s) return FROM_STYLE[s or "highlight"] or "lighten" end

--- Caixas em coordenadas da página (x, y, w, h) -> frações de 0 a 1 (7.2).
function Core.normalizeRects(boxes, page_w, page_h)
    local out = {}
    if not page_w or not page_h or page_w <= 0 or page_h <= 0 then return out end
    for __, b in ipairs(boxes or {}) do
        local x = Core.clamp01(b.x / page_w)
        local y = Core.clamp01(b.y / page_h)
        local w = math.min(Core.clamp01(b.w / page_w), 1 - x)
        local h = math.min(Core.clamp01(b.h / page_h), 1 - y)
        if w > 0 and h > 0 then
            out[#out + 1] = { x = Core.round4(x), y = Core.round4(y),
                              w = math.floor(w * 10000) / 10000, h = math.floor(h * 10000) / 10000 }
        end
    end
    return out
end

function Core.denormalizeRects(rects, page_w, page_h)
    local out = {}
    for __, r in ipairs(rects or {}) do
        out[#out + 1] = { x = r.x * page_w, y = r.y * page_h, w = r.w * page_w, h = r.h * page_h }
    end
    return out
end

--- Corta um texto em até n caracteres UTF-8 (pelo começo ou pelo fim).
function Core.utf8Cut(s, n, from_end)
    if not s then return nil end
    local chars = {}
    for ch in s:gmatch("[%z\1-\127\194-\244][\128-\191]*") do chars[#chars + 1] = ch end
    if #chars <= n then return s end
    if from_end then
        return table.concat(chars, "", #chars - n + 1, #chars)
    end
    return table.concat(chars, "", 1, n)
end

--- Assinatura do conteúdo de uma anotação do KOReader, para detectar edições.
function Core.annotationSignature(item)
    local function pos(p)
        if type(p) == "table" then
            return string.format("%s:%.1f:%.1f", tostring(p.page), p.x or 0, p.y or 0)
        end
        return tostring(p)
    end
    return table.concat({
        item.drawer and "h" or "b", pos(item.page), pos(item.pos0), pos(item.pos1),
        item.text or "", item.note or "", item.color or "", item.drawer or "",
    }, "\1")
end

--- Tipo PDSL de uma anotação do KOReader (mantém "note" vinda de outro cliente).
function Core.annotationKind(item)
    if item.drawer then return "highlight" end
    if item.pdsl_kind == "note" and item.note and item.note:match("%S") then return "note" end
    return "bookmark"
end

-- ------------------------------------------------------------------ Novidades do catálogo (SPEC 4.11 e 8.7)

local function numberText(part)
    local n = part.number or part.index
    if type(n) == "number" and n == math.floor(n) then return tostring(math.floor(n)) end
    return tostring(n)
end

--- "capítulo 4", "capítulos 4 a 7" ou "capítulos 4, 6 e 9".
function Core.partsText(parts)
    local nums = {}
    for __, p in ipairs(parts) do nums[#nums + 1] = p end
    local function idx(p) return (p.part or p).index or 0 end
    table.sort(nums, function(a, b) return idx(a) < idx(b) end)
    if #nums == 1 then return "capítulo " .. numberText(nums[1].part or nums[1]) end
    local list, contiguous = {}, true
    for i, p in ipairs(nums) do
        local part = p.part or p
        list[i] = numberText(part)
        if i > 1 and (part.index or 0) ~= ((nums[i - 1].part or nums[i - 1]).index or 0) + 1 then contiguous = false end
    end
    if contiguous then return "capítulos " .. list[1] .. " a " .. list[#list] end
    local last = table.remove(list)
    return "capítulos " .. table.concat(list, ", ") .. " e " .. last
end

--[[--
Transforma mudanças do catálogo em avisos, seguindo a SPEC 8.7.

@param changes lista de mudanças (4.11), em ordem
@param ctx { reading = {pubId=true}, series = {seriesId=true}, seen = {changeId=true},
             prefs = { new_parts = bool, new_volumes = bool, others = bool }, server = nome }
@return lista de { text, publicationId, fileId? }
]]
function Core.notificationsFor(changes, ctx)
    local prefs = ctx.prefs or {}
    local by_pub, order, others = {}, {}, {}
    local volumes_by_series, series_order = {}, {}
    for __, c in ipairs(changes or {}) do
        if not (ctx.seen and ctx.seen[c.id]) then
            local pub = c.publication
            if c.type == "publication.updated" and pub and c.newParts and #c.newParts > 0
                and ctx.reading and ctx.reading[pub.id] then
                if prefs.new_parts ~= false then
                    if not by_pub[pub.id] then
                        by_pub[pub.id] = { pub = pub, parts = {} }
                        order[#order + 1] = pub.id
                    end
                    for __, np in ipairs(c.newParts) do table.insert(by_pub[pub.id].parts, np) end
                end
            elseif c.type == "publication.added" and pub then
                local sid = pub.series and pub.series.id
                if sid and ctx.series and ctx.series[sid] then
                    if prefs.new_volumes ~= false then
                        if not volumes_by_series[sid] then
                            volumes_by_series[sid] = { name = pub.series.name, pubs = {} }
                            series_order[#series_order + 1] = sid
                        end
                        table.insert(volumes_by_series[sid].pubs, pub)
                    end
                elseif prefs.others then
                    others[#others + 1] = pub
                end
            end
        end
    end
    local out = {}
    for __, id in ipairs(order) do
        local e = by_pub[id]
        table.sort(e.parts, function(a, b) return ((a.part or {}).index or 0) < ((b.part or {}).index or 0) end)
        local first = e.parts[1]
        local verb = #e.parts == 1 and " disponível" or " disponíveis"
        out[#out + 1] = {
            text = (e.pub.title or "?") .. ": " .. Core.partsText(e.parts) .. verb,
            publicationId = id, fileId = first and first.fileId,
        }
    end
    for __, sid in ipairs(series_order) do
        local e = volumes_by_series[sid]
        Core.sortVolumes(e.pubs)
        local text
        if #e.pubs == 1 then
            local pos = e.pubs[1].series.position
            text = "Novo volume de " .. (e.name or "?") .. (pos and (": volume " .. numberText({ number = pos })) or "")
        else
            text = string.format("%d volumes novos de %s", #e.pubs, e.name or "?")
        end
        out[#out + 1] = { text = text, publicationId = e.pubs[1].id }
    end
    if #others == 1 then
        out[#out + 1] = { text = "Novo livro: " .. (others[1].title or "?"), publicationId = others[1].id }
    elseif #others > 1 then
        out[#out + 1] = { text = string.format("%d novos livros em %s", #others, ctx.server or "PDSL") }
    end
    return out
end

-- ------------------------------------------------------------------ Diversos

--- Junta a URL da api com um href relativo do servidor.
function Core.resolveHref(api, href)
    if not href then return nil end
    if href:match("^https?://") then return href end
    api = api:gsub("/+$", "")
    if href:sub(1, 1) ~= "/" then href = "/" .. href end
    return api .. href
end

--- Nome legível do arquivo dentro da publicação.
function Core.fileLabel(file)
    local label = Core.formatLabel(file.mediaType)
    if file.part then
        local n = file.part.number or file.part.index
        local t = "Parte " .. tostring(n)
        if file.part.title and file.part.title ~= "" then
            t = t .. ": " .. file.part.title
        end
        return t .. " (" .. label .. ")"
    end
    return label
end

function Core.authorsText(pub)
    local names = {}
    for _, a in ipairs(pub.authors or {}) do
        if a.name then table.insert(names, a.name) end
    end
    return table.concat(names, ", ")
end

function Core.humanSize(bytes)
    if not bytes then return "" end
    if bytes >= 1024 * 1024 then
        return string.format("%.1f MB", bytes / (1024 * 1024))
    end
    return string.format("%d KB", math.max(1, math.floor(bytes / 1024 + 0.5)))
end

-- ------------------------------------------------------------------ Metadados locais

--- Campos que o KOReader guarda por livro (BookInfo.props) e que o cache de
--- livros (CoverBrowser) e plugins como o SimpleUI leem para título, autores,
--- séries e etiquetas. Vão no custom_metadata.lua do .sdr do livro.
Core.LOCAL_PROPS = { "title", "authors", "series", "series_index", "language", "keywords", "description" }

local function nonEmpty(s)
    if type(s) ~= "string" then return nil end
    s = s:gsub("^%s+", ""):gsub("%s+$", "")
    return s ~= "" and s or nil
end

--- Metadados de um arquivo baixado no formato do KOReader. Vários autores e
--- assuntos são separados por "\n", como o KOReader faz. Uma parte de mangá
--- sem série vira um volume da "série" com o nome da publicação, para as partes
--- aparecerem juntas e em ordem.
function Core.localProps(pub, file)
    local props = {}
    local title = nonEmpty(pub.title)
    local subtitle = nonEmpty(pub.subtitle)
    if title and subtitle then title = title .. " - " .. subtitle end
    local part = file and file.part
    if part then
        local label = nonEmpty(part.title) or (part.index and ("#" .. tostring(part.index)))
        if label then title = (title and (title .. " - ") or "") .. label end
    end
    props.title = title

    local names = {}
    for _, a in ipairs(pub.authors or {}) do
        local n = nonEmpty(a.name)
        if n then names[#names + 1] = n end
    end
    props.authors = #names > 0 and table.concat(names, "\n") or nil

    local series = pub.series
    if type(series) == "table" and nonEmpty(series.name) then
        props.series = nonEmpty(series.name)
        props.series_index = tonumber(series.position)
    elseif part and nonEmpty(pub.title) then
        props.series = nonEmpty(pub.title)
        props.series_index = tonumber(part.index)
    end

    props.language = nonEmpty(pub.language)
    local subjects = {}
    for _, s in ipairs(pub.subjects or {}) do
        s = nonEmpty(s)
        if s then subjects[#subjects + 1] = s end
    end
    props.keywords = #subjects > 0 and table.concat(subjects, "\n") or nil
    props.description = nonEmpty(pub.description)
    return props
end

--- Junta os metadados novos do servidor aos que já estão no livro. `current`
--- são os do arquivo, `written` os que o plugin gravou da última vez. Um campo
--- que a pessoa mudou no KOReader (diferente do que o plugin gravou) fica como
--- está, inclusive um campo que ela apagou. Sem `written` (arquivo criado por
--- outra pessoa ou programa), todo campo preenchido conta como mudado à mão.
--- Devolve a tabela nova e se algo mudou.
function Core.mergeLocalProps(current, written, fresh)
    current = current or {}
    local out, changed = {}, false
    for k, v in pairs(current) do out[k] = v end
    for _, k in ipairs(Core.LOCAL_PROPS) do
        local edited
        if written then
            edited = current[k] ~= written[k]
        else
            edited = current[k] ~= nil
        end
        if not edited and out[k] ~= fresh[k] then
            out[k] = fresh[k]
            changed = true
        end
    end
    return out, changed
end

--- Extensão de uma imagem pelos primeiros bytes (capa baixada do servidor).
function Core.imageExtension(head)
    if type(head) ~= "string" then return nil end
    if head:sub(1, 3) == "\255\216\255" then return "jpg" end
    if head:sub(1, 8) == "\137PNG\r\n\26\n" then return "png" end
    if head:sub(1, 4) == "RIFF" and head:sub(9, 12) == "WEBP" then return "webp" end
    if head:sub(1, 4) == "GIF8" then return "gif" end
    return nil
end

-- ------------------------------------------------------------------ Download automático

-- Formato baixado quando a publicação tem vários: EPUB reflui no e-ink; entre os
-- de página fixa, CBZ abre mais rápido que PDF no KOReader.
Core.AUTO_FORMATS = { Core.EPUB, Core.CBZ, Core.PDF, Core.CBR }

--- Arquivos que o download automático baixa de uma publicação: todos os de um
--- só formato, em ordem de parte. O formato é o de um arquivo já baixado
--- (`handled(fileId)`), para não trazer o mesmo livro em outro formato; senão,
--- o primeiro de AUTO_FORMATS que a publicação tiver.
function Core.autoFiles(pub, handled)
    local by, order = {}, {}
    for _, f in ipairs(pub.files or {}) do
        if f.mediaType then
            by[f.mediaType] = by[f.mediaType] or {}
            table.insert(by[f.mediaType], f)
            if handled and f.id and handled(f.id) and f.mediaType ~= order[1] then
                table.insert(order, 1, f.mediaType)
            end
        end
    end
    for _, mt in ipairs(Core.AUTO_FORMATS) do order[#order + 1] = mt end
    for _, mt in ipairs(order) do
        local list = by[mt]
        if list then
            table.sort(list, function(a, b)
                local ia = a.part and a.part.index or 0
                local ib = b.part and b.part.index or 0
                return ia < ib
            end)
            return list
        end
    end
    return {}
end

--- Publicações de um feed que o download automático deve buscar: as que têm
--- algum arquivo (de autoFiles) ainda não tratado. Uma publicação sem a lista
--- de arquivos no feed entra para ser conferida.
--- opts.mode: "all" ou "new"; opts.since: RFC 3339, só para "new" (publicações
--- adicionadas no servidor a partir daí; partes novas das que já foram baixadas
--- também entram); opts.handled(fileId) -> true quando o arquivo já foi baixado
--- uma vez (mesmo que a pessoa o tenha apagado depois).
function Core.autoQueue(pubs, opts)
    local out = {}
    for _, p in ipairs(pubs or {}) do
        local pending, any_handled = p.files == nil, false
        for _, f in ipairs(p.files and Core.autoFiles(p, opts.handled) or {}) do
            if opts.handled and opts.handled(f.id) then
                any_handled = true
            else
                pending = true
            end
        end
        if pending and p.id and opts.mode == "new" and not any_handled then
            pending = opts.since ~= nil and p.addedAt ~= nil and not Core.isNewer(opts.since, p.addedAt)
        end
        if pending and p.id then out[#out + 1] = p.id end
    end
    return out
end

--- Se cabe um arquivo de `size` bytes deixando `reserve` livres. Sem saber o
--- espaço livre, deixa baixar.
function Core.fitsOnDisk(available, size, reserve)
    if not available then return true end
    return available - (size or 0) >= (reserve or 0)
end

return Core
