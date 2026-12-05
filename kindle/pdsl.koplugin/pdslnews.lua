--[[--
Avisos de novidades do catálogo (SPEC 4.11 e 8.7).

O KOReader não tem cliente WebSocket, e num e-reader o Wi-Fi fica desligado
quase sempre. Então o plugin consulta `GET /catalog/changes?since=…` quando a
rede conecta, ao abrir o catálogo e a cada hora enquanto o aparelho estiver
conectado. É o mesmo caminho que a SPEC 8.7 indica para apps em segundo plano.

@module pdslnews
]]

local ConfirmBox = require("ui/widget/confirmbox")
local InfoMessage = require("ui/widget/infomessage")
local Menu = require("ui/widget/menu")
local NetworkMgr = require("ui/network/manager")
local Notification = require("ui/widget/notification")
local UIManager = require("ui/uimanager")
local logger = require("logger")
local T = require("ffi/util").template
local _ = require("gettext")

local Core = require("pdslcore")

local POLL_INTERVAL = 3600
local MIN_INTERVAL = 600 -- não consulta de novo em menos de 10 min sem pedido
local KEEP = 30           -- itens guardados na lista de Novidades

-- Compartilhado entre instâncias (gerenciador de arquivos e leitor).
local last_poll = 0

local News = {}
News.__index = News

function News:new(plugin)
    local o = setmetatable({ plugin = plugin }, self)
    o.task = function()
        if NetworkMgr:isOnline() then o:poll(false) end
        UIManager:scheduleIn(POLL_INTERVAL, o.task)
    end
    return o
end

function News:enabled()
    local p = self.plugin
    return p:isLoggedIn() and Core.hasFeature(p.s.features, "catalog-events")
end

function News:start()
    UIManager:scheduleIn(POLL_INTERVAL, self.task)
end

function News:stop()
    UIManager:unschedule(self.task)
end

function News:prefs()
    local s = self.plugin.s
    s.notify = s.notify or { new_parts = true, new_volumes = true, others = false }
    return s.notify
end

function News:prefsMenu()
    local function toggle(key, text, help)
        return {
            text = text,
            help_text = help,
            checked_func = function() return self:prefs()[key] end,
            callback = function()
                local prefs = self:prefs()
                prefs[key] = not prefs[key]
                self.plugin:save()
            end,
        }
    end
    return {
        toggle("new_parts", _("Capítulos novos do que estou lendo"),
            _("Ex.: \"Berserk: capítulo 4 disponível\".")),
        toggle("new_volumes", _("Volumes novos das minhas séries"),
            _("Ex.: \"Novo volume de Berserk: volume 42\".")),
        toggle("others", _("Outros livros novos")),
    }
end

-- Publicações com progresso e séries já lidas (SPEC 8.7, "já começou a ler").
function News:readingContext()
    local ok, pubs = self.plugin:api():all("/catalog/reading", "publications", 20)
    local reading, series = {}, {}
    if ok then
        for __, pub in ipairs(pubs) do
            reading[pub.id] = true
            if pub.series and pub.series.id then series[pub.series.id] = true end
        end
    end
    return reading, series
end

--- Consulta as mudanças e mostra avisos. `interactive` = pedido pelo usuário.
function News:poll(interactive)
    if not self:enabled() then return end
    local now = os.time()
    if not interactive and now - last_poll < MIN_INTERVAL then return end
    last_poll = now
    local p = self.plugin
    local s = p.s
    local api = p:api()

    if not s.changes_until then
        -- Primeira vez: só marca o ponto de partida, sem avisar o que já existia.
        local res = { api:catalogChanges(nil) } -- ok, mudanças (vazio), until
        if res[1] and res[3] then s.changes_until = res[3]; p:save() end
        return
    end
    local ok, changes, until_, status = api:catalogChanges(s.changes_until)
    if not ok then
        if status == 410 then
            -- Histórico descartado no servidor: recomeça do zero (SPEC 4.2.1).
            s.changes_until = nil
            p:save()
            return self:poll(true)
        end
        if status == 401 then p:sessionExpired() end
        logger.warn("PDSL: falha ao buscar novidades", status)
        return
    end
    if #changes > 0 then
        local reading, series = self:readingContext()
        local notes = Core.notificationsFor(changes, {
            reading = reading, series = series, prefs = self:prefs(), server = p:serverName(),
        })
        self:remember(notes)
        self:show(notes)
    end
    s.changes_until = until_ or s.changes_until
    p:save()
end

function News:remember(notes)
    local s = self.plugin.s
    s.news = s.news or {}
    for i = #notes, 1, -1 do
        local n = notes[i]
        table.insert(s.news, 1, { text = n.text, publicationId = n.publicationId, fileId = n.fileId, at = os.time() })
    end
    while #s.news > KEEP do table.remove(s.news) end
end

function News:show(notes)
    if #notes == 0 then return end
    local p = self.plugin
    if p.book then
        -- Lendo: só um aviso discreto, sem tirar a pessoa do livro.
        UIManager:show(Notification:new{
            text = #notes == 1 and notes[1].text or T(_("%1 novidades na biblioteca"), #notes),
        })
        return
    end
    if #notes == 1 and notes[1].publicationId then
        UIManager:show(ConfirmBox:new{
            text = notes[1].text,
            ok_text = _("Ver"),
            cancel_text = _("Depois"),
            ok_callback = function() self:open(notes[1]) end,
        })
        return
    end
    local lines = {}
    for __, n in ipairs(notes) do lines[#lines + 1] = "• " .. n.text end
    UIManager:show(InfoMessage:new{
        text = _("Novidades na biblioteca:") .. "\n\n" .. table.concat(lines, "\n") ..
            "\n\n" .. _("Veja em Biblioteca PDSL → Novidades."),
    })
end

--- Abre a publicação de um aviso, na primeira parte nova se houver (SPEC 8.7).
function News:open(n)
    if not n.publicationId then return end
    NetworkMgr:runWhenOnline(function()
        if n.fileId then
            self.plugin:openPublicationFile(n.publicationId, nil, n.fileId)
        else
            self.plugin:onPDSLShowCatalog(function(browser) browser:showPublication(n.publicationId) end)
        end
    end)
end

function News:showList()
    local p = self.plugin
    local items = {}
    for __, n in ipairs(p.s.news or {}) do
        items[#items + 1] = {
            text = n.text,
            mandatory = os.date("%d/%m", n.at),
            callback = function() self:open(n) end,
        }
    end
    items[#items + 1] = {
        text = _("Procurar novidades agora"),
        bold = true,
        callback = function()
            NetworkMgr:runWhenOnline(function()
                self:poll(true)
                if self.menu then UIManager:close(self.menu) end
                self:showList()
            end)
        end,
    }
    self.menu = Menu:new{
        title = _("Novidades"),
        item_table = items,
        is_borderless = true,
        is_popout = false,
        covers_fullscreen = true,
        title_bar_fm_style = true,
        onMenuChoice = function(_menu, item)
            if item.callback then
                UIManager:close(self.menu)
                item.callback()
            end
        end,
    }
    UIManager:show(self.menu)
end

return News
