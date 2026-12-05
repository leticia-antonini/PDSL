--[[--
Navegador do catálogo PDSL: feeds, busca, detalhes da publicação e download.

@module pdslbrowser
]]

local ButtonDialog = require("ui/widget/buttondialog")
local InfoMessage = require("ui/widget/infomessage")
local Menu = require("ui/widget/menu")
local MultiInputDialog = require("ui/widget/multiinputdialog")
local NetworkMgr = require("ui/network/manager")
local Notification = require("ui/widget/notification")
local TextViewer = require("ui/widget/textviewer")
local UIManager = require("ui/uimanager")
local logger = require("logger")
local T = require("ffi/util").template
local _ = require("gettext")

local Core = require("pdslcore")

local PDSLBrowser = Menu:extend{
    title = _("Biblioteca PDSL"),
    is_popout = false,
    is_borderless = true,
    title_bar_fm_style = true,
    title_bar_left_icon = "appbar.search",
    covers_fullscreen = true,
    -- plugin = instância de main.lua (api, downloads, abrir livro)
    plugin = nil,
}

function PDSLBrowser:init()
    self.stack = {}
    self.onLeftButtonTap = function() self:askSearch() end
    self.item_table = {}
    Menu.init(self)
    self:showRoot()
end

local function loading()
    local info = Notification:new{ text = _("Carregando…") }
    UIManager:show(info)
    UIManager:forceRePaint()
    UIManager:close(info)
end

function PDSLBrowser:showError(prefix, err, status)
    UIManager:show(InfoMessage:new{
        text = prefix .. "\n\n" .. self.plugin.Api.errorText(err, status),
    })
end

-- ------------------------------------------------------------------ Navegação

function PDSLBrowser:showRoot()
    self.stack = {}
    self:openFeed("/catalog", self.plugin:serverName(), true)
end

--- Abre um feed (navegação + publicações). `replace` não empilha.
function PDSLBrowser:openFeed(href, title, replace, header_items)
    loading()
    local ok, feed, status = self.plugin:api():feed(href)
    if not ok then
        if status == 401 then return self.plugin:sessionExpired() end
        return self:showError(_("Não foi possível abrir o catálogo."), feed, status)
    end
    local state = { href = href, title = feed.title or title, items = {}, next = nil, ids = {} }
    for __, it in ipairs(header_items or {}) do table.insert(state.items, it) end
    if feed.id == "root" or href == "/catalog" then
        -- Atalhos que a SPEC garante (4.1), antes da navegação do servidor.
        table.insert(state.items, self:navItem(_("Continuar lendo"), "/catalog/reading"))
        table.insert(state.items, self:navItem(_("Adicionados recentemente"), "/catalog/recent"))
    end
    self:appendFeed(state, feed)
    if not replace and self.current then
        table.insert(self.stack, self.current)
    end
    self.current = state
    self:render()
end

function PDSLBrowser:navItem(title, href)
    local series_id = href and href:match("^/series/([^/?]+)/publications")
    return {
        text = title,
        mandatory = "›",
        callback = function()
            if series_id and Core.hasFeature(self.plugin.s.features, "series") then
                self:openSeries(series_id, title)
            else
                self:openFeed(href, title)
            end
        end,
    }
end

function PDSLBrowser:appendFeed(state, feed)
    for __, nav in ipairs(feed.navigation or {}) do
        local dup = false
        for __, it in ipairs(state.items) do
            if it.text == nav.title then dup = true break end
        end
        if not dup then
            table.insert(state.items, self:navItem(nav.title, nav.href))
        end
    end
    state.ids = state.ids or {}
    for __, pub in ipairs(feed.publications or {}) do
        -- Paginação pode repetir itens; descarta pelo id (SPEC 4.2).
        if not state.ids[pub.id] then
            state.ids[pub.id] = true
            table.insert(state.items, self:pubItem(pub))
        end
    end
    state.next = feed.page and feed.page.next or nil
end

function PDSLBrowser:pubItem(pub)
    local title = pub.title or "?"
    if pub.subtitle and pub.subtitle ~= "" then title = title .. " — " .. pub.subtitle end
    if pub.series and pub.series.position and self.current_series_id
        and pub.series.id == self.current_series_id then
        title = "#" .. tostring(pub.series.position) .. " · " .. title
    end
    local authors = Core.authorsText(pub)
    local text = authors ~= "" and (title .. "\n" .. authors) or title
    return {
        text = text,
        pub_id = pub.id,
        callback = function() self:showPublication(pub.id) end,
    }
end

function PDSLBrowser:render()
    local items = {}
    for __, it in ipairs(self.current.items) do
        if it.pub_id then
            -- ✓ = já existe algum arquivo desta publicação no aparelho.
            it.mandatory = self.plugin:hasLocalCopy(it.pub_id) and "✓" or nil
        end
        table.insert(items, it)
    end
    if #items == 0 then
        table.insert(items, { text = _("(vazio)"), dim = true, callback = function() end })
    end
    if self.current.next then
        table.insert(items, {
            text = _("Carregar mais…"),
            bold = true,
            callback = function() self:loadMore() end,
        })
    end
    self.paths = self.stack -- habilita a seta de voltar do Menu
    self:switchItemTable(self.current.title, items, -1)
end

function PDSLBrowser:loadMore()
    local state = self.current
    if not state.next then return end
    loading()
    local ok, feed, status = self.plugin:api():feed(state.next)
    if not ok then
        if self.plugin.Api.isInvalidCursor(feed, status) then
            -- Cursor expirou: recomeça da primeira página (SPEC 4.2).
            if state.filters then return self:search(state.filters, true) end
            if state.href then return self:openFeed(state.href, state.title, true, state.header) end
        end
        return self:showError(_("Não foi possível carregar mais itens."), feed, status)
    end
    local before = #state.items
    self:appendFeed(state, feed)
    self:render()
    -- Leva para a página onde estão os itens novos.
    local page = math.ceil((before + 1) / self.perpage)
    if page > 1 then self:onGotoPage(page) end
end

function PDSLBrowser:onReturn()
    local prev = table.remove(self.stack)
    if prev then
        self.current = prev
        self:render()
    end
    return true
end

function PDSLBrowser:onMenuSelect(item)
    if item.callback then
        NetworkMgr:runWhenOnline(function() item.callback() end)
    end
    return true
end

function PDSLBrowser:refreshCurrent()
    if not self.current then return end
    if self.current.filters then return self:search(self.current.filters, true) end
    self:openFeed(self.current.href, self.current.title, true, self.current.header)
end

-- ------------------------------------------------------------------ Busca (SPEC 4.3)

local FORMAT_CHOICES = {
    { label = _("todos"), formats = nil },
    { label = "EPUB", formats = { Core.EPUB } },
    { label = "PDF", formats = { Core.PDF } },
    { label = _("quadrinhos"), formats = { Core.CBZ, Core.CBR } },
}

function PDSLBrowser:searchInfo()
    local info = self.plugin.s.search_info or {}
    local filters, sorts = {}, info.sort or { "title", "added" }
    for __, f in ipairs(info.filters or { "q", "author", "series", "language", "format" }) do filters[f] = true end
    return filters, sorts
end

--- Tela de busca com filtros. `st` guarda o que já foi digitado ao trocar opções.
function PDSLBrowser:askSearch(st)
    local filters, sorts = self:searchInfo()
    st = st or self.last_search or { q = "", author = "", language = "", identifier = "", fmt = 1, sort = nil }
    local fields = {
        { text = st.q or "", hint = _("Texto: título, autor, série…") },
    }
    local keys = { "q" }
    if filters.author then
        table.insert(fields, { text = st.author or "", hint = _("Autor (nome exato)") })
        table.insert(keys, "author")
    end
    if filters.language then
        table.insert(fields, { text = st.language or "", hint = _("Idioma, ex.: pt ou en") })
        table.insert(keys, "language")
    end
    if filters.identifier then
        table.insert(fields, { text = st.identifier or "", hint = _("Identificador, ex.: isbn:9788573517897") })
        table.insert(keys, "identifier")
    end
    local dialog
    local function collect()
        local values = dialog:getFields()
        for i, k in ipairs(keys) do st[k] = values[i] end
        return st
    end
    local function reopen()
        collect()
        UIManager:close(dialog)
        self:askSearch(st)
    end
    local sort_label = st.sort and (Core.SORT_LABELS[st.sort] or st.sort) or _("padrão")
    local option_row = {}
    if filters.format then
        table.insert(option_row, {
            text = T(_("Formato: %1"), FORMAT_CHOICES[st.fmt or 1].label),
            callback = function()
                st.fmt = (st.fmt or 1) % #FORMAT_CHOICES + 1
                reopen()
            end,
        })
    end
    table.insert(option_row, {
        text = T(_("Ordem: %1"), sort_label),
        callback = function()
            -- Ciclo: padrão -> cada ordenação que o servidor anuncia -> padrão.
            local idx = 0
            for i, v in ipairs(sorts) do if v == st.sort then idx = i end end
            st.sort = sorts[idx + 1]
            reopen()
        end,
    })
    dialog = MultiInputDialog:new{
        title = _("Buscar na biblioteca"),
        fields = fields,
        buttons = {
            option_row,
            {
                {
                    text = _("Limpar"),
                    callback = function()
                        UIManager:close(dialog)
                        self.last_search = nil
                        self:askSearch()
                    end,
                },
                {
                    text = _("Cancelar"),
                    id = "close",
                    callback = function() UIManager:close(dialog) end,
                },
                {
                    text = _("Buscar"),
                    is_enter_default = true,
                    callback = function()
                        collect()
                        UIManager:close(dialog)
                        self.last_search = st
                        local f = {
                            q = st.q,
                            authors = st.author ~= "" and { st.author } or nil,
                            languages = Core.splitList(st.language),
                            identifiers = Core.splitList(st.identifier),
                            formats = FORMAT_CHOICES[st.fmt or 1].formats,
                            sort = st.sort,
                        }
                        NetworkMgr:runWhenOnline(function() self:search(f) end)
                    end,
                },
            },
        },
    }
    UIManager:show(dialog)
    dialog:onShowKeyboard()
end

--- Busca com filtros (ou texto simples). `replace` não empilha.
function PDSLBrowser:search(filters, replace)
    if type(filters) == "string" then filters = { q = filters } end
    loading()
    local ok, feed, status = self.plugin:api():searchWith(filters)
    if not ok then
        return self:showError(_("A busca falhou."), feed, status)
    end
    local label = filters.q and filters.q ~= "" and filters.q or _("filtros")
    local state = { href = nil, filters = filters, title = T(_("Busca: %1"), label), items = {}, ids = {} }
    self:appendFeed(state, feed)
    if not replace and self.current then table.insert(self.stack, self.current) end
    self.current = state
    self:render()
end

-- ------------------------------------------------------------------ Séries (SPEC 4.9)

function PDSLBrowser:openSeries(series_id, name)
    loading()
    local header = {}
    local ok, series = self.plugin:api():series(series_id)
    if ok and type(series) == "table" then
        name = series.name or name
        local summary = Core.seriesSummary(series)
        local ids = Core.identifierLines(series.identifiers)
        if summary ~= "" or #ids > 0 or series.description then
            table.insert(header, {
                text = summary ~= "" and summary or _("Sobre a série"),
                dim = true,
                mandatory = "ⓘ",
                callback = function()
                    local body = {}
                    if summary ~= "" then body[#body + 1] = summary end
                    if series.description then body[#body + 1] = (series.description:gsub("<[^>]+>", "")) end
                    if #ids > 0 then body[#body + 1] = _("Identificadores:") .. "\n" .. table.concat(ids, "\n") end
                    UIManager:show(TextViewer:new{ title = name, text = table.concat(body, "\n\n") })
                end,
            })
        end
    end
    self.current_series_id = series_id
    self:openFeed("/series/" .. series_id .. "/publications", name, false, header)
    if self.current then self.current.header = header end
end

-- ------------------------------------------------------------------ Publicação

function PDSLBrowser:showPublication(pub_id)
    loading()
    local ok, pub, status = self.plugin:api():publication(pub_id)
    if not ok then
        return self:showError(_("Não foi possível abrir a publicação."), pub, status)
    end
    self.plugin:rememberPublication(pub)
    local progress = self.plugin:fetchProgress(pub.id)

    local lines = { pub.title or "?" }
    if pub.subtitle and pub.subtitle ~= "" then table.insert(lines, pub.subtitle) end
    local authors = Core.authorsText(pub)
    if authors ~= "" then table.insert(lines, authors) end
    if pub.series and pub.series.name then
        local sl = pub.series.name
        if pub.series.position then sl = sl .. " #" .. tostring(pub.series.position) end
        table.insert(lines, sl)
    end
    if progress and progress.locator then
        table.insert(lines, T(_("Lido: %1%"), math.floor((progress.locator.progression or 0) * 100 + 0.5)))
    end

    local dialog
    local buttons = {}
    local files = {}
    for __, f in ipairs(pub.files or {}) do
        if Core.isSupported(f.mediaType) then table.insert(files, f) end
    end
    table.sort(files, function(a, b)
        if (a.part ~= nil) ~= (b.part ~= nil) then return a.part == nil end
        if a.part and b.part then return (a.part.index or 0) < (b.part.index or 0) end
        return Core.formatLabel(a.mediaType) < Core.formatLabel(b.mediaType)
    end)

    -- "Continuar lendo": abre o arquivo do progresso salvo, se estiver baixado.
    local resume_file = progress and Core.findFile(pub, progress.fileId)
    if resume_file and self.plugin:localPath(resume_file.id) then
        table.insert(buttons, {{
            text = _("Continuar lendo"),
            callback = function()
                UIManager:close(dialog)
                self.plugin:openBook(self.plugin:localPath(resume_file.id))
            end,
        }})
    end

    local parts = 0
    for __, f in ipairs(files) do
        if f.part then parts = parts + 1 end
        local path = self.plugin:localPath(f.id)
        local label = Core.fileLabel(f)
        local text
        if path then
            text = T(_("Abrir %1"), label)
        else
            text = T(_("Baixar %1 · %2"), label, Core.humanSize(f.size))
        end
        table.insert(buttons, {{
            text = text,
            align = "left",
            callback = function()
                UIManager:close(dialog)
                if path then
                    self.plugin:openBook(path)
                else
                    self:download(pub, { f }, true)
                end
            end,
        }})
    end
    if parts > 1 then
        table.insert(buttons, {{
            text = _("Baixar todas as partes que faltam"),
            callback = function()
                UIManager:close(dialog)
                local missing = {}
                for __, f in ipairs(files) do
                    if f.part and not self.plugin:localPath(f.id) then table.insert(missing, f) end
                end
                self:download(pub, missing, false)
            end,
        }})
    end
    if #files == 0 then
        table.insert(buttons, {{ text = _("Nenhum formato que o KOReader abre"), enabled = false }})
    end
    if pub.series and pub.series.id and Core.hasFeature(self.plugin.s.features, "series") then
        table.insert(buttons, {{
            text = T(_("Ver a série: %1"), pub.series.name or "?"),
            callback = function()
                UIManager:close(dialog)
                self:openSeries(pub.series.id, pub.series.name)
            end,
        }})
    end
    local id_lines = Core.identifierLines(pub.identifiers)
    table.insert(buttons, {
        {
            text = _("Descrição"),
            enabled = (pub.description ~= nil and pub.description ~= "") or #id_lines > 0,
            callback = function()
                local body = (pub.description or ""):gsub("<[^>]+>", "")
                if #id_lines > 0 then
                    body = body .. (body ~= "" and "\n\n" or "") .. _("Identificadores:") .. "\n" .. table.concat(id_lines, "\n")
                end
                UIManager:show(TextViewer:new{ title = pub.title, text = body })
            end,
        },
        {
            text = _("Fechar"),
            callback = function() UIManager:close(dialog) end,
        },
    })
    dialog = ButtonDialog:new{
        title = table.concat(lines, "\n"),
        title_align = "center",
        buttons = buttons,
    }
    UIManager:show(dialog)
end

--- Baixa uma lista de arquivos; se `open_after` e for só um, oferece abrir.
function PDSLBrowser:download(pub, files, open_after)
    if #files == 0 then
        UIManager:show(InfoMessage:new{ text = _("Nada para baixar."), timeout = 2 })
        return
    end
    local done, last_path = 0, nil
    for i, f in ipairs(files) do
        local info = InfoMessage:new{
            text = T(_("Baixando %1 (%2 de %3)…"), Core.fileLabel(f), i, #files),
        }
        UIManager:show(info)
        UIManager:forceRePaint()
        local ok, res, status = self.plugin:downloadFile(pub, f)
        UIManager:close(info)
        if not ok then
            logger.warn("PDSL: download falhou", f.id, res, status)
            self:showError(T(_("Falha ao baixar %1."), Core.fileLabel(f)), res, status)
            break
        end
        done = done + 1
        last_path = res
    end
    if done == 0 then return end
    self:refreshItemMarks()
    if open_after and done == 1 then
        UIManager:show(require("ui/widget/confirmbox"):new{
            text = T(_("Salvo em:\n%1\n\nAbrir agora?"), last_path),
            ok_text = _("Ler"),
            cancel_text = _("Depois"),
            ok_callback = function() self.plugin:openBook(last_path) end,
        })
    else
        UIManager:show(InfoMessage:new{ text = T(_("%1 arquivo(s) baixado(s)."), done), timeout = 3 })
    end
end

-- Atualiza a marca ✓ sem buscar o feed de novo.
function PDSLBrowser:refreshItemMarks()
    if not self.current then return end
    self:render()
end

return PDSLBrowser
