--[[--
Sincroniza marcadores, destaques e notas do KOReader com o PDSL (SPEC 7).

O KOReader guarda as anotações do livro aberto em `ui.annotation.annotations`.
Cada item recebe um campo `pdsl_id` (UUID) que fica salvo no .sdr do livro.
Um retrato (`snapshot`) do que já foi enviado permite descobrir criações,
edições e exclusões feitas no aparelho, inclusive offline.

@module pdslannotations
]]

local Event = require("ui/event")
local UIManager = require("ui/uimanager")
local logger = require("logger")

local Core = require("pdslcore")

local Ann = {}
Ann.__index = Ann

local NOTE_LIMIT, TEXT_LIMIT, CONTEXT = 10000, 4000, 64

function Ann:new(plugin)
    local o = setmetatable({ plugin = plugin }, self)
    o.scan_task = function()
        o.scan_scheduled = false
        o:sync(false)
    end
    return o
end

function Ann:enabled()
    local p = self.plugin
    return p.book ~= nil and p:isLoggedIn() and Core.hasFeature(p.s.features, "annotations")
        and p.ui.annotation ~= nil
end

-- Estado salvo: s.ann[pubId][id] = retrato; s.ann_pending[id] = corpo do PUT.
function Ann:store()
    local s = self.plugin.s
    s.ann = s.ann or {}
    s.ann_pending = s.ann_pending or {}
    s.ann_other = s.ann_other or {}
    local pub = self.plugin.book.publicationId
    s.ann[pub] = s.ann[pub] or {}
    return s.ann[pub], s.ann_pending
end

local function nowSec() return os.time() end

-- Um updatedAt sempre maior que o anterior, mesmo com o relógio parado.
local function nextUpdatedAt(prev)
    local t = nowSec()
    local p = prev and Core.parseTime(prev)
    if p and t <= p then t = p + 0.001 end
    return Core.formatTime(t)
end

-- ------------------------------------------------------------------ KOReader -> PDSL

function Ann:isRolling() return self.plugin.ui.rolling ~= nil end

-- Contexto antes e depois de um trecho de EPUB (até 64 caracteres cada).
function Ann:context(pos0, pos1)
    local doc = self.plugin.ui.document
    local ok, before, after = pcall(doc.getSelectedWordContext, doc, "", 12, pos0, pos1, false)
    if not ok then return nil, nil end
    before = before and Core.utf8Cut(before, CONTEXT, true)
    after = after and Core.utf8Cut(after, CONTEXT)
    return before ~= "" and before or nil, after ~= "" and after or nil
end

function Ann:pageLocatorFor(page)
    local p = self.plugin
    local doc = p.ui.document
    local file = p:openFileObject()
    local pub = p:publication()
    local seq = pub and Core.sequenceOf(pub, file) or { file }
    return Core.pageLocator(Core.pageProgression(seq, file.id, page, p.page_counts), page, doc:getPageCount())
end

--- Converte um item do KOReader no corpo do PUT. nil se não der.
function Ann:toPdsl(item, snap)
    local p = self.plugin
    local book = p.book
    local kind = Core.annotationKind(item)
    local created = snap and snap.createdAt
        or Core.formatTime(Core.parseLocalDatetime(item.datetime) or nowSec())
    local a = {
        id = item.pdsl_id,
        publicationId = book.publicationId,
        fileId = book.fileId,
        fileSha256 = book.fileSha256,
        kind = kind,
        createdAt = created,
        deleted = false,
    }
    if item.note and item.note:match("%S") then
        a.note = Core.utf8Cut(item.note, NOTE_LIMIT)
    end
    if self:isRolling() then
        local start_xp = item.pos0 or item.page
        local loc = p:epubLocatorAt(start_xp)
        if not loc then return nil end
        if kind == "highlight" then
            local end_loc = p:epubLocatorAt(item.pos1) or loc
            if end_loc.href ~= loc.href then
                -- Um destaque não atravessa capítulos (7.2): corta no fim do capítulo.
                end_loc = Core.epubLocator(end_loc.progression, loc.href, 1)
            end
            local text = item.text and item.text ~= "" and Core.utf8Cut(item.text, TEXT_LIMIT) or nil
            if not text then return nil end
            local before, after = self:context(item.pos0, item.pos1)
            loc.text = { highlight = text, before = before, after = after }
            a.locator = loc
            a["end"] = end_loc
            a.color = Core.colorToPdsl(item.color)
            a.style = Core.drawerToStyle(item.drawer)
        else
            a.locator = loc
        end
    else
        local page = type(item.page) == "number" and item.page or (item.pos0 and item.pos0.page)
        if not page then return nil end
        a.locator = self:pageLocatorFor(page)
        if kind == "highlight" then
            local doc = p.ui.document
            local boxes = item.pboxes
            if item.ext and item.ext[page] then boxes = item.ext[page].pboxes end
            if not boxes and item.pos0 and item.pos1 then
                local ok, b = pcall(doc.getPageBoxesFromPositions, doc, page, item.pos0, item.pos1)
                if ok then boxes = b end
            end
            local okd, dims = pcall(doc.getNativePageDimensions, doc, page)
            local rects = okd and dims and Core.normalizeRects(boxes, dims.w, dims.h) or {}
            if #rects == 0 then
                -- Sem regiões (ex.: página sem camada de texto) não é um destaque válido.
                a.kind = "bookmark"
            else
                a.rects = rects
                a.color = Core.colorToPdsl(item.color)
                a.style = Core.drawerToStyle(item.drawer)
                if item.text and item.text ~= "" then
                    a.locator.text = { highlight = Core.utf8Cut(item.text, TEXT_LIMIT) }
                end
            end
        end
    end
    if a.kind == "note" and not a.note then a.kind = "bookmark" end
    return a
end

-- ------------------------------------------------------------------ PDSL -> KOReader

-- Acha o trecho de um destaque de EPUB pelo texto, no capítulo certo (7.7).
function Ann:findHighlight(loc)
    local p = self.plugin
    local doc = p.ui.document
    local text = loc.text and loc.text.highlight
    if not text or text == "" then return nil end
    local lines = {}
    for line in text:gmatch("[^\n]+") do
        line = line:gsub("^%s+", ""):gsub("%s+$", "")
        if line ~= "" then lines[#lines + 1] = line end
    end
    if #lines == 0 then return nil end
    local start_pat = Core.utf8Cut(lines[1], 120)
    local end_pat = Core.utf8Cut(lines[#lines], 120, true)
    local want = Core.spineIndexOf(p:getSpine(), loc.href)

    local function search(pat)
        local ok, hits = pcall(doc.findAllText, doc, pat, false, 0, 500, false)
        return ok and hits or {}
    end
    local function chapterPos(xp)
        local n = Core.fragmentIndex(xp)
        if not n then return nil end
        local y0, y1 = p:fragmentRange(n)
        local ok, y = pcall(doc.getPosFromXPointer, doc, xp)
        if not (y0 and ok and y) then return n, 0 end
        return n, (y - y0) / (y1 - y0)
    end

    local best, best_d
    for __, h in ipairs(search(start_pat)) do
        local n, cp = chapterPos(h.start)
        if not want or n == want then
            local d = math.abs((cp or 0) - (loc.chapterProgression or 0))
            if not best or d < best_d then best, best_d = h, d end
        end
    end
    if not best then return nil end
    if start_pat == end_pat and #lines == 1 and Core.utf8Cut(lines[1], 120) == lines[1] then
        return best.start, best["end"]
    end
    -- Fim: a primeira ocorrência do fim do texto depois do começo.
    local end_xp
    for __, h in ipairs(search(end_pat)) do
        local cmp = doc:compareXPointers(best.start, h["end"])
        if cmp and cmp > 0 then
            if not end_xp or doc:compareXPointers(h["end"], end_xp) > 0 then end_xp = h["end"] end
        end
    end
    if not end_xp then return nil end
    return best.start, end_xp
end

--- Item do KOReader para uma anotação do servidor. nil = só na lista.
function Ann:fromPdsl(a)
    local p = self.plugin
    local doc = p.ui.document
    local loc = a.locator
    if not loc then return nil end
    local item = {
        pdsl_id = a.id,
        pdsl_kind = a.kind,
        datetime = Core.formatLocalDatetime(Core.parseTime(a.createdAt) or nowSec()),
        datetime_updated = a.updatedAt and Core.formatLocalDatetime(Core.parseTime(a.updatedAt)) or nil,
        note = a.note,
    }
    if self:isRolling() then
        if loc.type ~= "epub" then return nil end
        if a.kind == "highlight" then
            local pos0, pos1 = self:findHighlight(loc)
            if not pos0 then return nil end
            item.page, item.pos0, item.pos1 = pos0, pos0, pos1
            item.text = loc.text.highlight
            item.drawer = Core.styleToDrawer(a.style)
            item.color = Core.colorFromPdsl(a.color)
        else
            local xp = p:xpointerAt(loc.href, loc.chapterProgression)
            if not xp then return nil end
            item.page = xp
        end
    else
        if loc.type ~= "page" or not loc.page or loc.page > doc:getPageCount() then return nil end
        item.page = loc.page
        if a.kind == "highlight" then
            local okd, dims = pcall(doc.getNativePageDimensions, doc, loc.page)
            if not okd or not dims or not a.rects or #a.rects == 0 then return nil end
            local boxes = Core.denormalizeRects(a.rects, dims.w, dims.h)
            local first, last = boxes[1], boxes[#boxes]
            item.pboxes = boxes
            item.pos0 = { page = loc.page, x = first.x + 1, y = first.y + first.h / 2 }
            item.pos1 = { page = loc.page, x = last.x + last.w - 1, y = last.y + last.h / 2 }
            item.text = loc.text and loc.text.highlight or ""
            item.drawer = Core.styleToDrawer(a.style)
            item.color = Core.colorFromPdsl(a.color)
        end
    end
    local okc, chapter = pcall(p.ui.toc.getTocTitleByPage, p.ui.toc, item.page)
    if okc and chapter and chapter ~= "" then item.chapter = chapter end
    return item
end

-- ------------------------------------------------------------------ Mudanças no livro aberto

function Ann:findIndex(id)
    for i, item in ipairs(self.plugin.ui.annotation.annotations) do
        if item.pdsl_id == id then return i, item end
    end
end

function Ann:addLocal(item)
    local ui = self.plugin.ui
    self.applying = true
    local index = ui.annotation:addItem(item)
    local flags = { item, index_modified = index }
    if item.drawer then flags.nb_highlights_added = 1 end
    ui:handleEvent(Event:new("AnnotationsModified", flags))
    self.applying = false
end

function Ann:removeLocal(index)
    local ui = self.plugin.ui
    self.applying = true
    local item = table.remove(ui.annotation.annotations, index)
    local flags = { item, index_modified = -index }
    if item.drawer then flags.nb_highlights_added = -1 end
    ui:handleEvent(Event:new("AnnotationsModified", flags))
    self.applying = false
end

function Ann:replaceLocal(index, new_item)
    self:removeLocal(index)
    self:addLocal(new_item)
end

-- ------------------------------------------------------------------ Sincronização

--- Compara as anotações do KOReader com o retrato e marca o que mudou.
function Ann:scan()
    local snaps, pending = self:store()
    local p = self.plugin
    local present = {}
    for __, item in ipairs(p.ui.annotation.annotations) do
        if not item.pdsl_id then
            item.pdsl_id = Core.uuid7()
            item.pdsl_kind = Core.annotationKind(item)
        end
        present[item.pdsl_id] = true
        local snap = snaps[item.pdsl_id]
        local sig = Core.annotationSignature(item)
        if not snap or snap.sig ~= sig or snap.deleted then
            local ok, body = pcall(self.toPdsl, self, item, snap)
            if ok and body then
                body.updatedAt = nextUpdatedAt(snap and snap.updatedAt)
                snaps[item.pdsl_id] = {
                    sig = sig, updatedAt = body.updatedAt, createdAt = body.createdAt,
                    fileId = body.fileId, kind = body.kind, materialized = true,
                }
                pending[item.pdsl_id] = body
            else
                logger.warn("PDSL: anotação não convertida", item.pdsl_id, body)
            end
        end
    end
    for id, snap in pairs(snaps) do
        if snap.materialized and not snap.deleted and snap.fileId == p.book.fileId and not present[id] then
            snap.deleted = true
            snap.updatedAt = nextUpdatedAt(snap.updatedAt)
            pending[id] = {
                id = id, publicationId = p.book.publicationId, kind = snap.kind,
                createdAt = snap.createdAt, updatedAt = snap.updatedAt, deleted = true,
            }
        end
    end
    p:save()
end

--- Aplica a versão do servidor de uma anotação ao livro aberto e ao retrato.
function Ann:applyRemote(a)
    local snaps, pending = self:store()
    local p = self.plugin
    pending[a.id] = nil
    local index = self:findIndex(a.id)
    if a.deleted then
        if index then self:removeLocal(index) end
        snaps[a.id] = { deleted = true, updatedAt = a.updatedAt, createdAt = a.createdAt,
                        kind = a.kind, fileId = a.fileId, materialized = false }
        return
    end
    if a.fileId ~= p.book.fileId then
        snaps[a.id] = { updatedAt = a.updatedAt, createdAt = a.createdAt, kind = a.kind,
                        fileId = a.fileId, materialized = false, uploaded = true }
        if index then self:removeLocal(index) end
        return
    end
    local ok, item = pcall(self.fromPdsl, self, a)
    if not ok then logger.warn("PDSL: anotação recebida não convertida", a.id, item) end
    if not ok or not item then
        snaps[a.id] = { updatedAt = a.updatedAt, createdAt = a.createdAt, kind = a.kind,
                        fileId = a.fileId, materialized = false, uploaded = true, unplaced = true }
        return
    end
    if index then self:replaceLocal(index, item) else self:addLocal(item) end
    snaps[a.id] = {
        sig = Core.annotationSignature(item), updatedAt = a.updatedAt, createdAt = a.createdAt,
        fileId = a.fileId, kind = a.kind, materialized = true, uploaded = true,
    }
end

--- Envia um pendente. Devolve true se ele saiu da fila.
function Ann:sendOne(id)
    local s = self.plugin.s
    s.ann = s.ann or {}
    s.ann_pending = s.ann_pending or {}
    local snaps, pending = s.ann, s.ann_pending
    local body = pending[id]
    if not body then return true end
    local ok, res, status = self.plugin:api():putAnnotation(body)
    local pub_snaps = snaps[body.publicationId] or {}
    if ok then
        pending[id] = nil
        if pub_snaps[id] then pub_snaps[id].uploaded = true end
        return true
    end
    if status == 409 and type(res) == "table" then
        -- O servidor tem uma versão mais nova: ela substitui a local (7.3, passo 7).
        if self.plugin.book and self.plugin.book.publicationId == body.publicationId then
            self:applyRemote(res)
        else
            pending[id] = nil
            pub_snaps[id] = { updatedAt = res.updatedAt, createdAt = res.createdAt, kind = res.kind,
                              fileId = res.fileId, materialized = false, uploaded = true, stale = true }
        end
        return true
    end
    if status == 400 or status == 404 then
        logger.warn("PDSL: anotação recusada", id, status, type(res) == "table" and res.detail or res)
        pending[id] = nil
        return true
    end
    if status == 401 then self.plugin:sessionExpired() end
    return false
end

--- Envia todos os pendentes (de qualquer livro).
function Ann:flushAll()
    local pending = self.plugin.s.ann_pending
    if not pending or next(pending) == nil then return 0, 0 end
    local ids = {}
    for id in pairs(pending) do ids[#ids + 1] = id end
    local sent, failed = 0, 0
    for __, id in ipairs(ids) do
        if self:sendOne(id) then sent = sent + 1 else failed = failed + 1 end
        if not self.plugin.s.token then break end
    end
    self.plugin:save()
    return sent, failed
end

--- Busca as anotações do servidor para o livro aberto e junta com as locais.
function Ann:pull()
    local p = self.plugin
    local snaps, pending = self:store()
    local ok, list, status = p:api():annotationsOf(p.book.publicationId)
    if not ok then
        if status == 401 then p:sessionExpired() end
        return false
    end
    local remote, other = {}, {}
    for __, a in ipairs(list) do
        remote[a.id] = true
        local snap = snaps[a.id]
        if not pending[a.id] then
            local index = self:findIndex(a.id)
            local newer = not snap or Core.isNewer(a.updatedAt, snap.updatedAt)
            if newer or (a.fileId == p.book.fileId and not index and not (snap and snap.materialized)) then
                self:applyRemote(a)
            end
        end
        if a.fileId ~= p.book.fileId or (snaps[a.id] and snaps[a.id].unplaced) then
            other[#other + 1] = a
        end
    end
    -- Enviadas antes e ausentes agora: apagadas em outro aparelho.
    for id, snap in pairs(snaps) do
        if snap.uploaded and not snap.deleted and not remote[id] and not pending[id] then
            local index = self:findIndex(id)
            if index then self:removeLocal(index) end
            snaps[id] = nil
        end
    end
    p.s.ann_other[p.book.publicationId] = other
    p:save()
    return true
end

--- Ciclo completo: detectar mudanças locais, enviar e receber.
function Ann:sync(with_pull)
    if not self:enabled() then return end
    self:scan()
    local NetworkMgr = require("ui/network/manager")
    if not NetworkMgr:isOnline() then return end
    self:flushAll()
    if with_pull then self:pull() end
    UIManager:setDirty(self.plugin.ui.dialog, "ui")
end

function Ann:onModified()
    if self.applying or not self:enabled() then return end
    if not self.scan_scheduled then
        self.scan_scheduled = true
        UIManager:scheduleIn(5, self.scan_task)
    end
end

function Ann:onClose()
    UIManager:unschedule(self.scan_task)
    self.scan_scheduled = false
    if not self:enabled() then return end
    pcall(self.sync, self, false)
end

--- Anotações que não puderam ser desenhadas neste arquivo (outro formato ou
--- texto não encontrado), para mostrar só na lista (7.7).
function Ann:otherAnnotations()
    if not self.plugin.book then return {} end
    return (self.plugin.s.ann_other or {})[self.plugin.book.publicationId] or {}
end

return Ann
