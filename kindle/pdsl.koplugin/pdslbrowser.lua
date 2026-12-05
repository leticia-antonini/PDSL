--[[--
Navegador do catálogo PDSL: feeds, busca, detalhes da publicação e download.

@module pdslbrowser
]]

local ButtonDialog = require("ui/widget/buttondialog")
local InfoMessage = require("ui/widget/infomessage")
local InputDialog = require("ui/widget/inputdialog")
local Menu = require("ui/widget/menu")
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
function PDSLBrowser:openFeed(href, title, replace)
    loading()
    local ok, feed, status = self.plugin:api():feed(href)
    if not ok then
        if status == 401 then return self.plugin:sessionExpired() end
        return self:showError(_("Não foi possível abrir o catálogo."), feed, status)
    end
    local state = { href = href, title = feed.title or title, items = {}, next = nil }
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
    return {
        text = title,
        mandatory = "›",
        callback = function() self:openFeed(href, title) end,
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
    for __, pub in ipairs(feed.publications or {}) do
        table.insert(state.items, self:pubItem(pub))
    end
    state.next = feed.page and feed.page.next or nil
end

function PDSLBrowser:pubItem(pub)
    local title = pub.title or "?"
    if pub.subtitle and pub.subtitle ~= "" then title = title .. " — " .. pub.subtitle end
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
    local href, title = self.current.href, self.current.title
    self:openFeed(href, title, true)
end

-- ------------------------------------------------------------------ Busca

function PDSLBrowser:askSearch()
    local dialog
    dialog = InputDialog:new{
        title = _("Buscar na biblioteca"),
        input_hint = _("título, autor ou série"),
        buttons = {{
            {
                text = _("Cancelar"),
                id = "close",
                callback = function() UIManager:close(dialog) end,
            },
            {
                text = _("Buscar"),
                is_enter_default = true,
                callback = function()
                    local q = dialog:getInputText()
                    UIManager:close(dialog)
                    if q and q:match("%S") then
                        NetworkMgr:runWhenOnline(function() self:search(q) end)
                    end
                end,
            },
        }},
    }
    UIManager:show(dialog)
    dialog:onShowKeyboard()
end

function PDSLBrowser:search(q)
    loading()
    local ok, feed, status = self.plugin:api():search(q)
    if not ok then
        return self:showError(_("A busca falhou."), feed, status)
    end
    local state = { href = nil, title = T(_("Busca: %1"), q), items = {} }
    self:appendFeed(state, feed)
    if self.current then table.insert(self.stack, self.current) end
    self.current = state
    self:render()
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
        local s = pub.series.name
        if pub.series.position then s = s .. " #" .. tostring(pub.series.position) end
        table.insert(lines, s)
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
    table.insert(buttons, {
        {
            text = _("Descrição"),
            enabled = pub.description ~= nil and pub.description ~= "",
            callback = function()
                UIManager:show(TextViewer:new{
                    title = pub.title,
                    text = (pub.description or ""):gsub("<[^>]+>", ""),
                })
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
