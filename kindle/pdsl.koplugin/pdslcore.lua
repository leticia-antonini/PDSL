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

return Core
