--[[--
Cliente PDSL para KOReader: catálogo, download e sincronização da posição de
leitura com um servidor PDSL (ver SPEC.md na raiz do repositório).

Roda em qualquer aparelho com KOReader. O alvo principal são Kindles e-ink
desbloqueados, que não têm SDK de apps.

@module koplugin.pdsl
]]

local ConfirmBox = require("ui/widget/confirmbox")
local DataStorage = require("datastorage")
local Device = require("device")
local Dispatcher = require("dispatcher")
local Event = require("ui/event")
local InfoMessage = require("ui/widget/infomessage")
local LuaSettings = require("luasettings")
local MultiInputDialog = require("ui/widget/multiinputdialog")
local NetworkMgr = require("ui/network/manager")
local Notification = require("ui/widget/notification")
local UIManager = require("ui/uimanager")
local WidgetContainer = require("ui/widget/container/widgetcontainer")
local lfs = require("libs/libkoreader-lfs")
local logger = require("logger")
local util = require("util")
local T = require("ffi/util").template
local _ = require("gettext")

local Annotations = require("pdslannotations")
local Api = require("pdslapi")
local Core = require("pdslcore")
local News = require("pdslnews")

-- SPEC 6.4: no máximo a cada 30 s, e só se a posição mudou.
local PUSH_DELAY = 30
-- Evita buscar o progresso de novo a cada acordar do aparelho.
local PULL_DEBOUNCE = 25

local PDSL = WidgetContainer:extend{
    name = "pdsl",
    is_doc_only = false,
}

PDSL.Api = Api

-- ------------------------------------------------------------------ Configuração

local settings_obj -- compartilhado entre instâncias (gerenciador de arquivos e leitor)

function PDSL:loadSettings()
    if not settings_obj then
        settings_obj = LuaSettings:open(DataStorage:getSettingsDir() .. "/pdsl.lua")
    end
    self.store = settings_obj
    self.s = settings_obj.data
    self.s.books = self.s.books or {}       -- caminho local -> {publicationId, fileId, ...}
    self.s.pubs = self.s.pubs or {}         -- publicationId -> publicação (cache)
    self.s.pending = self.s.pending or {}   -- publicationId -> progresso ainda não enviado
    self.s.positions = self.s.positions or {} -- publicationId -> {readAt, fileId} da última posição conhecida
    self.s.auto_files = self.s.auto_files or {} -- fileId -> true: já baixado uma vez (não baixa de novo sozinho)
    self.s.auto_download = self.s.auto_download or { mode = "all" }
end

function PDSL:save()
    self.store:flush()
end

function PDSL:onFlushSettings()
    if self.store then self.store:flush() end
end

function PDSL:isLoggedIn()
    return self.s.token ~= nil and self.s.api ~= nil
end

function PDSL:serverName()
    return self.s.server_name or _("Biblioteca PDSL")
end

function PDSL:api()
    if not self._api or self._api.token ~= self.s.token or self._api.api ~= self.s.api then
        self._api = Api:new{ api = self.s.api, token = self.s.token }
    end
    return self._api
end

-- ------------------------------------------------------------------ Ciclo de vida

function PDSL:init()
    self:loadSettings()
    self.pull_at = 0
    self.push_task = function()
        self.push_scheduled = false
        self:pushPosition(false)
    end
    self.annotations = Annotations:new(self)
    self.news = News:new(self)
    self:onDispatcherRegisterActions()
    self.ui.menu:registerToMainMenu(self)
    self.news:start()
    UIManager:scheduleIn(3, function() self:backfillLocalMetadata() end)
    if not self.ui.document and NetworkMgr:isOnline() then self:scheduleAutoDownload(10) end
end

function PDSL:onCloseWidget()
    self.auto_run = nil
    UIManager:unschedule(self.push_task)
    if self.annotations then UIManager:unschedule(self.annotations.scan_task) end
    if self.news then self.news:stop() end
end

-- Marcador, destaque ou nota criado, editado ou apagado no KOReader.
function PDSL:onAnnotationsModified()
    if self.annotations then self.annotations:onModified() end
end

function PDSL:onDispatcherRegisterActions()
    Dispatcher:registerAction("pdsl_show_catalog", {
        category = "none", event = "PDSLShowCatalog", title = _("Biblioteca PDSL"), general = true,
    })
    Dispatcher:registerAction("pdsl_sync_now", {
        category = "none", event = "PDSLSyncNow", title = _("PDSL: sincronizar posição"), reader = true,
    })
end

function PDSL:addToMainMenu(menu_items)
    menu_items.pdsl = {
        text = _("Biblioteca PDSL"),
        sorting_hint = "search",
        sub_item_table_func = function() return self:menuTable() end,
    }
end

function PDSL:menuTable()
    local items = {}
    if self:isLoggedIn() then
        table.insert(items, {
            text = _("Abrir catálogo"),
            callback = function() self:onPDSLShowCatalog() end,
        })
        if Core.hasFeature(self.s.features, "catalog-events") then
            table.insert(items, {
                text_func = function()
                    local n = #(self.s.news or {})
                    return n > 0 and T(_("Novidades (%1)"), n) or _("Novidades")
                end,
                callback = function() self.news:showList() end,
            })
        end
        if self.book then
            table.insert(items, {
                text = _("Sincronizar posição e anotações agora"),
                callback = function() self:onPDSLSyncNow() end,
            })
            if Core.hasFeature(self.s.features, "annotations") then
                table.insert(items, {
                    text_func = function()
                        return T(_("Anotações de outros arquivos (%1)"), #self.annotations:otherAnnotations())
                    end,
                    enabled_func = function() return #self.annotations:otherAnnotations() > 0 end,
                    callback = function() self:showOtherAnnotations() end,
                })
            end
        end
        table.insert(items, {
            text_func = function()
                local count = 0
                for __ in pairs(self.s.pending) do count = count + 1 end
                for __ in pairs(self.s.ann_pending or {}) do count = count + 1 end
                return T(_("Enviar pendentes (%1)"), count)
            end,
            enabled_func = function()
                return next(self.s.pending) ~= nil or next(self.s.ann_pending or {}) ~= nil
            end,
            callback = function()
                NetworkMgr:runWhenOnline(function()
                    self:flushPending(true)
                    local sent, failed = self.annotations:flushAll()
                    if sent + failed > 0 then
                        UIManager:show(InfoMessage:new{
                            text = T(_("Anotações: %1 enviada(s), %2 com erro."), sent, failed), timeout = 3,
                        })
                    end
                end)
            end,
        })
        if Core.hasFeature(self.s.features, "catalog-events") then
            table.insert(items, {
                text = _("Avisos de novidades"),
                sub_item_table = self.news:prefsMenu(),
            })
        end
        items[#items].separator = true
        table.insert(items, {
            text = T(_("Conectado: %1 em %2"), self.s.username or "?", self:serverName()),
            enabled = false,
        })
        table.insert(items, {
            text = _("Desconectar este aparelho"),
            keep_menu_open = true,
            callback = function(touchmenu) self:confirmLogout(touchmenu) end,
        })
    else
        table.insert(items, {
            text = _("Conectar a um servidor PDSL"),
            keep_menu_open = true,
            callback = function(touchmenu) self:showLogin(touchmenu) end,
        })
    end
    if self:isLoggedIn() then
        local function modeItem(mode, text)
            return {
                text = text,
                radio = true,
                checked_func = function() return self:autoMode() == mode end,
                callback = function() self:setAutoMode(mode) end,
            }
        end
        table.insert(items, {
            text_func = function()
                local m = self:autoMode()
                local which = m == "all" and _("toda a biblioteca") or m == "new" and _("só novos") or _("desligado")
                return T(_("Baixar ao conectar no Wi-Fi: %1"), which)
            end,
            help_text = _("Ao conectar no Wi-Fi, baixa um por vez os livros do servidor que ainda não estão no aparelho, enquanto você não está lendo. Um livro que você apagar não é baixado de novo. Para quando restariam menos de 300 MB livres."),
            sub_item_table = {
                modeItem("all", _("Toda a biblioteca")),
                modeItem("new", _("Só livros novos e partes novas")),
                modeItem("off", _("Desligado")),
                {
                    text = _("Baixar agora"),
                    separator = true,
                    enabled_func = function() return not self.auto_run end,
                    callback = function()
                        NetworkMgr:runWhenOnline(function() self:startAutoDownload(true) end)
                    end,
                },
                {
                    text = _("Parar downloads em andamento"),
                    enabled_func = function() return self.auto_run ~= nil end,
                    callback = function() self:stopAutoDownload(_("Downloads parados.")) end,
                },
            },
        })
        table.insert(items, {
            text = _("Atualizar dados e capas na biblioteca"),
            help_text = _("Grava título, autores, série e capa do servidor nos livros baixados, para a biblioteca do KOReader e plugins como o SimpleUI mostrarem esses dados. Campos editados à mão ficam como estão."),
            enabled_func = function() return next(self.s.books) ~= nil end,
            callback = function()
                NetworkMgr:runWhenOnline(function()
                    local info = InfoMessage:new{ text = _("Atualizando…") }
                    UIManager:show(info)
                    UIManager:forceRePaint()
                    local done, failed = self:refreshLibraryMetadata()
                    UIManager:close(info)
                    if done then
                        UIManager:show(InfoMessage:new{
                            text = T(_("%1 livro(s) atualizado(s), %2 com erro."), done, failed), timeout = 3,
                        })
                    end
                end)
            end,
        })
    end
    table.insert(items, {
        text = _("Pasta de download"),
        help_text = _("Onde os livros baixados do servidor são salvos."),
        callback = function() self:chooseDownloadDir() end,
    })
    return items
end

-- ------------------------------------------------------------------ Login (SPEC 2 e 3)

--- Guarda o que a descoberta informa e avisa sobre versão mais nova (SPEC 2.1).
function PDSL:applyDiscovery(disc)
    self.s.server_name = disc.name
    self.s.features = disc.features
    self.s.search_info = disc.search
    self.s.limits = disc.limits
    self.s.pdsl_version = disc.pdsl
    self.s.discovered_at = os.time()
    if disc.api and disc.api ~= self.s.api and self.s.token then
        -- O servidor mudou de endereço público: segue o novo.
        self.s.api = disc.api
    end
    local status = Core.versionStatus(disc.pdsl)
    if status ~= "ok" and self.s.version_warned ~= disc.pdsl then
        self.s.version_warned = disc.pdsl
        UIManager:show(InfoMessage:new{
            text = status == "newer"
                and T(_("O servidor usa o PDSL %1, mais novo que este plugin (até %2). Pode ser que algo não funcione até você atualizar o plugin."), disc.pdsl, Core.KNOWN_MAJOR .. "." .. Core.KNOWN_MINOR)
                or T(_("O servidor usa o PDSL %1, que este plugin não conhece."), tostring(disc.pdsl)),
        })
    end
    self:save()
end

--- Relê /.well-known/pdsl no máximo uma vez por dia (SPEC 2.1).
function PDSL:refreshDiscovery(force)
    if not self:isLoggedIn() or not self.s.address then return end
    if not force and self.s.discovered_at and os.time() - self.s.discovered_at < 24 * 3600 then return end
    local ok, disc = Api.discover(self.s.address)
    if ok then self:applyDiscovery(disc) end
end

function PDSL:deviceName()
    local model = Device.model or (Device.isKindle and Device:isKindle() and "Kindle") or "e-reader"
    return "KOReader (" .. tostring(model) .. ")"
end

function PDSL:showLogin(touchmenu)
    local dialog
    dialog = MultiInputDialog:new{
        title = _("Conectar a um servidor PDSL"),
        fields = {
            { text = self.s.address or "", hint = _("Endereço, ex.: 192.168.0.10:8080") },
            { text = self.s.username or "", hint = _("Usuário") },
            { text = "", hint = _("Senha"), text_type = "password" },
        },
        buttons = {{
            {
                text = _("Cancelar"),
                id = "close",
                callback = function() UIManager:close(dialog) end,
            },
            {
                text = _("Entrar"),
                callback = function()
                    local address, username, password = unpack(dialog:getFields())
                    username = util.trim(username or "")
                    if address == "" or username == "" or password == "" then
                        UIManager:show(InfoMessage:new{ text = _("Preencha endereço, usuário e senha."), timeout = 2 })
                        return
                    end
                    UIManager:close(dialog)
                    NetworkMgr:runWhenOnline(function()
                        self:doLogin(address, username, password, touchmenu)
                    end)
                end,
            },
        }},
    }
    UIManager:show(dialog)
    dialog:onShowKeyboard()
end

function PDSL:doLogin(address, username, password, touchmenu)
    local info = InfoMessage:new{ text = _("Conectando…") }
    UIManager:show(info)
    UIManager:forceRePaint()
    local ok, disc, status = Api.discover(address)
    if not ok then
        UIManager:close(info)
        UIManager:show(InfoMessage:new{
            text = _("Servidor não encontrado.") .. "\n\n" .. Api.errorText(disc, status),
        })
        return
    end
    local client = Api:new{ api = disc.api }
    local lok, res, lstatus = client:login(username, password, self:deviceName())
    UIManager:close(info)
    if not lok then
        local msg = lstatus == 401 and _("Usuário ou senha incorretos.") or Api.errorText(res, lstatus)
        UIManager:show(InfoMessage:new{ text = _("Não foi possível entrar.") .. "\n\n" .. msg })
        return
    end
    -- Outra conta ou outro servidor: o que estava pendente não vale mais.
    if self.s.api ~= disc.api or self.s.username ~= username then
        self.s.pending = {}
        self.s.positions = {}
        self.s.last_sync = nil
        self.s.ann = {}
        self.s.ann_pending = {}
        self.s.ann_other = {}
        self.s.changes_until = nil
        self.s.news = {}
    end
    self.s.address = address
    self.s.api = disc.api
    self:applyDiscovery(disc)
    self.s.username = username
    self.s.token = res.token
    self.s.device_id = res.deviceId
    self:save()
    UIManager:show(InfoMessage:new{
        text = T(_("Conectado a %1.\nEste aparelho aparece como \"%2\"."), self:serverName(), self:deviceName()),
        timeout = 3,
    })
    if touchmenu then touchmenu:updateItems() end
end

function PDSL:confirmLogout(touchmenu)
    UIManager:show(ConfirmBox:new{
        text = _("Desconectar este aparelho do servidor? Os livros baixados continuam no aparelho."),
        ok_text = _("Desconectar"),
        ok_callback = function()
            if NetworkMgr:isOnline() then pcall(function() self:api():logout() end) end
            self.s.token = nil
            self.s.device_id = nil
            self.s.pending = {}
            self:save()
            if touchmenu then touchmenu:updateItems() end
        end,
    })
end

--- Token revogado ou expirado (401).
function PDSL:sessionExpired()
    self.s.token = nil
    self:save()
    UIManager:show(InfoMessage:new{
        text = _("Este aparelho foi desconectado do servidor PDSL. Conecte de novo pelo menu Biblioteca PDSL."),
    })
end

-- ------------------------------------------------------------------ Catálogo e download

--- Abre o catálogo. `after_open(browser)` roda depois que ele aparece.
function PDSL:onPDSLShowCatalog(after_open)
    if not self:isLoggedIn() then
        self:showLogin()
        return true
    end
    NetworkMgr:runWhenOnline(function()
        self:refreshDiscovery(false)
        local PDSLBrowser = require("pdslbrowser")
        if self.browser then UIManager:close(self.browser) end
        self.browser = PDSLBrowser:new{
            plugin = self,
            close_callback = function()
                if self.browser then UIManager:close(self.browser) end
                self.browser = nil
            end,
        }
        UIManager:show(self.browser)
        if type(after_open) == "function" then
            UIManager:nextTick(function() after_open(self.browser) end)
        else
            -- Aproveita a conexão para ver se há novidades (SPEC 8.7).
            UIManager:scheduleIn(1, function() self.news:poll(false) end)
        end
    end)
    return true
end

function PDSL:downloadDir()
    local dir = self.s.download_dir
    if not dir then
        local home = G_reader_settings:readSetting("home_dir")
        if not home then
            local ok, fmutil = pcall(require, "apps/filemanager/filemanagerutil")
            home = ok and fmutil.getDefaultDir and fmutil.getDefaultDir() or Device.home_dir or DataStorage:getDataDir()
        end
        dir = home .. "/PDSL"
    end
    return dir
end

function PDSL:chooseDownloadDir()
    local PathChooser = require("ui/widget/pathchooser")
    local start = self:downloadDir()
    if lfs.attributes(start, "mode") ~= "directory" then
        start = start:match("^(.*)/[^/]*$") or "/"
    end
    UIManager:show(PathChooser:new{
        select_file = false,
        path = start,
        onConfirm = function(path)
            self.s.download_dir = path
            self:save()
            UIManager:show(InfoMessage:new{ text = T(_("Livros serão salvos em:\n%1"), path), timeout = 3 })
        end,
    })
end

function PDSL:rememberPublication(pub)
    self.s.pubs[pub.id] = pub
    self:save()
end

local function fileExists(path)
    return path and lfs.attributes(path, "mode") == "file"
end

--- Caminho local de um arquivo do servidor, se baixado.
function PDSL:localPath(file_id)
    for path, b in pairs(self.s.books) do
        if b.fileId == file_id then
            if fileExists(path) then return path end
        end
    end
end

function PDSL:hasLocalCopy(pub_id)
    for path, b in pairs(self.s.books) do
        if b.publicationId == pub_id and fileExists(path) then return true end
    end
    return false
end

function PDSL:downloadFile(pub, file)
    local dir = self:downloadDir()
    if lfs.attributes(dir, "mode") ~= "directory" then
        util.makePath(dir)
    end
    local name = pub.title or pub.id
    if pub.subtitle and pub.subtitle ~= "" then name = name .. " - " .. pub.subtitle end
    if file.part then
        name = name .. string.format(" - %03d", file.part.index or 0)
        if file.part.title and file.part.title ~= "" then name = name .. " " .. file.part.title end
    end
    name = name .. "." .. Core.extension(file.mediaType)
    local safe = util.getSafeFilename(name, dir)
    local path = dir .. "/" .. safe
    -- Outra publicação com o mesmo título já ocupa o nome: "Título (2).epub".
    local base, ext = safe:match("^(.*)(%.[^.]+)$")
    local n = 1
    while fileExists(path) and not (self.s.books[path] and self.s.books[path].fileId == file.id) do
        n = n + 1
        path = string.format("%s/%s (%d)%s", dir, base or safe, n, ext or "")
    end
    local ok, res, status = self:api():download(file.href, path)
    if not ok then
        if status == 401 then self:sessionExpired() end
        return false, res, status
    end
    self.s.books[path] = {
        publicationId = pub.id,
        fileId = file.id,
        fileSha256 = file.sha256,
        mediaType = file.mediaType,
        pages = file.pages,
        title = pub.title,
    }
    self.s.pubs[pub.id] = pub
    self.s.auto_files[file.id] = true
    self:save()
    self:writeLocalMetadata(path, pub, file, true)
    return true, path
end

-- ------------------------------------------------------------------ Download automático

--[[
Ao conectar no Wi-Fi, baixa os livros do servidor que ainda não estão no
aparelho: toda a biblioteca ou só os adicionados depois de ligar a opção (mais
as partes novas do que já foi baixado). Um arquivo por vez, só fora da leitura,
porque o download do KOReader trava a tela enquanto dura. Um arquivo baixado
uma vez não volta sozinho se a pessoa apagá-lo. Para quando o espaço livre
ficaria abaixo de AUTO_RESERVE.
]]
local AUTO_RESERVE = 300 * 1024 * 1024
local AUTO_MAX_PAGES = 200

function PDSL:autoMode()
    return self.s.auto_download.mode or "off"
end

function PDSL:setAutoMode(mode)
    local a = self.s.auto_download
    if mode == "new" and a.mode ~= "new" then a.since = Core.formatTime(os.time()) end
    a.mode = mode
    self:save()
    if mode ~= "off" then self:scheduleAutoDownload(1) end
end

function PDSL:scheduleAutoDownload(delay)
    if self.auto_scheduled then return end
    self.auto_scheduled = true
    UIManager:scheduleIn(delay or 5, function()
        self.auto_scheduled = false
        self:startAutoDownload(false)
    end)
end

function PDSL:freeSpace(dir)
    if not util.diskUsage then return nil end
    local ok, usage = pcall(util.diskUsage, dir)
    return ok and type(usage) == "table" and usage.available or nil
end

--- Monta a fila e começa. `interactive`: pedido pelo menu (avisa até quando não
--- há nada a baixar, e roda mesmo com a opção desligada).
function PDSL:startAutoDownload(interactive)
    if self.auto_run or not self:isLoggedIn() then return end
    if not interactive and self:autoMode() == "off" then return end
    if self.ui.document or not NetworkMgr:isOnline() then return end
    local ok, pubs, status = self:api():all("/catalog/recent", "publications", AUTO_MAX_PAGES)
    if not ok then
        if status == 401 then return self:sessionExpired() end
        if interactive then
            UIManager:show(InfoMessage:new{ text = _("Não foi possível listar o catálogo.") .. "\n\n" .. Api.errorText(pubs, status) })
        end
        return
    end
    local mode = self:autoMode()
    if mode == "off" then mode = "all" end
    local queue = Core.autoQueue(pubs, {
        mode = mode, since = self.s.auto_download.since,
        handled = function(file_id) return self.s.auto_files[file_id] or self:localPath(file_id) ~= nil end,
    })
    if #queue == 0 then
        if interactive then
            UIManager:show(InfoMessage:new{ text = _("Todos os livros já estão no aparelho."), timeout = 3 })
        end
        return
    end
    self.auto_run = { queue = queue, next_pub = 1, files = {}, done = 0, failed = 0, total = #queue }
    UIManager:scheduleIn(1, function() self:autoDownloadStep() end)
end

function PDSL:stopAutoDownload(reason)
    local run = self.auto_run
    if not run then return end
    self.auto_run = nil
    if run.done > 0 or reason then
        local text = run.done > 0 and T(_("PDSL: %1 arquivo(s) baixado(s)."), run.done) or ""
        if reason then text = (text ~= "" and (text .. " ") or "PDSL: ") .. reason end
        UIManager:show(Notification:new{ text = text })
    end
    if run.done > 0 then
        local fc = self.ui.file_chooser
        if fc and fc.refreshPath then pcall(fc.refreshPath, fc) end
    end
end

--- Baixa um arquivo e agenda o próximo.
function PDSL:autoDownloadStep()
    local run = self.auto_run
    if not run then return end
    if self.ui.document then return self:stopAutoDownload() end
    if not NetworkMgr:isOnline() then return self:stopAutoDownload() end

    -- Próximo arquivo; quando acabam os da publicação, busca a próxima.
    while #run.files == 0 do
        local pub_id = run.queue[run.next_pub]
        if not pub_id then return self:stopAutoDownload() end
        run.next_pub = run.next_pub + 1
        local ok, pub, status = self:api():publication(pub_id)
        if ok and type(pub) == "table" then
            self.s.pubs[pub.id] = pub
            local handled = function(file_id) return self.s.auto_files[file_id] or self:localPath(file_id) ~= nil end
            for __, f in ipairs(Core.autoFiles(pub, handled)) do
                if not self.s.auto_files[f.id] then
                    if self:localPath(f.id) then
                        self.s.auto_files[f.id] = true
                    else
                        table.insert(run.files, { pub = pub, file = f })
                    end
                end
            end
        elseif status == 401 then
            self:stopAutoDownload()
            return self:sessionExpired()
        else
            run.failed = run.failed + 1
        end
    end

    local item = table.remove(run.files, 1)
    local dir = self:downloadDir()
    if lfs.attributes(dir, "mode") ~= "directory" then util.makePath(dir) end
    if not Core.fitsOnDisk(self:freeSpace(dir), item.file.size, AUTO_RESERVE) then
        return self:stopAutoDownload(_("Pouco espaço livre; os outros livros ficam para depois."))
    end
    local label = item.pub.title or item.pub.id
    if item.file.part then label = label .. " · " .. Core.fileLabel(item.file) end
    UIManager:show(Notification:new{
        text = T(_("PDSL: baixando %1 (%2 de %3)"), label, run.next_pub - 1, run.total),
    })
    UIManager:forceRePaint()
    local ok, res, status = self:downloadFile(item.pub, item.file)
    if ok then
        run.done = run.done + 1
    else
        run.failed = run.failed + 1
        logger.warn("PDSL: download automático", item.file.id, status, res)
        if status == 401 then
            self:stopAutoDownload()
            return self:sessionExpired()
        end
    end
    UIManager:scheduleIn(1, function() self:autoDownloadStep() end)
end

-- ------------------------------------------------------------------ Metadados na biblioteca do KOReader

--[[
Grava título, autores, série, idioma, assuntos e descrição no
custom_metadata.lua do livro, o mesmo arquivo que *Informações do livro* usa
quando a pessoa edita um campo, e a capa do servidor como capa personalizada.
O cache de livros do KOReader (CoverBrowser) aplica esses dados ao extrair as
informações do livro, e é desse cache que a biblioteca em mosaico ou lista e
plugins como o SimpleUI (abas Biblioteca, Autores, Séries e Etiquetas) leem.
Campos que a pessoa mudou no KOReader não são sobrescritos.
]]

local function docSettings()
    local ok, DocSettings = pcall(require, "docsettings")
    return ok and DocSettings or nil
end

--- Faz o KOReader ler de novo as informações do livro.
function PDSL:refreshBookInfo(path)
    -- O CoverBrowser carrega o módulo como "bookinfomanager"; sem ele não há cache.
    local bim = package.loaded["bookinfomanager"]
    if type(bim) == "table" and bim.deleteBookInfo then
        local ok, err = pcall(bim.deleteBookInfo, bim, path)
        if not ok then logger.warn("PDSL: cache de livros", err) end
    end
    UIManager:broadcastEvent(Event:new("InvalidateMetadataCache", path))
    UIManager:broadcastEvent(Event:new("BookMetadataChanged"))
end

--- Baixa a capa da publicação como capa personalizada do livro. Não troca uma
--- capa que a pessoa escolheu. Devolve true se a capa mudou.
function PDSL:downloadCover(path, pub)
    local DocSettings = docSettings()
    local book = self.s.books[path]
    local href = type(pub.cover) == "table" and pub.cover.href
    if not DocSettings or not book or not href then return false end
    local current = DocSettings:findCustomCoverFile(path)
    if current and not book.coverSet then return false end
    if current and book.coverSet == pub.updatedAt then return false end

    local cache = DataStorage:getDataDir() .. "/cache"
    util.makePath(cache)
    local tmp = cache .. "/pdsl-cover"
    local ok, res, status = self:api():download(href, tmp)
    if not ok then
        if status ~= 404 then logger.warn("PDSL: capa", status, res) end
        return false
    end
    local fh = io.open(tmp, "rb")
    local head = fh and fh:read(16)
    if fh then fh:close() end
    local ext = Core.imageExtension(head)
    if not ext then
        os.remove(tmp)
        return false
    end
    local image = tmp .. "." .. ext
    os.rename(tmp, image)
    if current then os.remove(current) end
    local done = DocSettings:flushCustomCover(path, image)
    os.remove(image)
    if done then
        book.coverSet = pub.updatedAt or true
        self:save()
    end
    return done and true or false
end

--- Grava os metadados do servidor no livro baixado em `path`.
function PDSL:writeLocalMetadata(path, pub, file, with_cover)
    local DocSettings = docSettings()
    if not DocSettings or not path or type(pub) ~= "table" then return false end
    local book = self.s.books[path]
    if not file and book then file = Core.findFile(pub, book.fileId) end
    local fresh = Core.localProps(pub, file)

    local existing = DocSettings:findCustomMetadataFile(path)
    local cs = DocSettings.openSettingsFile(existing)
    local props, changed = Core.mergeLocalProps(cs:readSetting("custom_props"),
        existing and book and book.localProps or nil, fresh)
    if changed and next(props) ~= nil then
        if cs:readSetting("doc_props") == nil then cs:saveSetting("doc_props", {}) end
        cs:saveSetting("custom_props", props)
        if not cs:flushCustomMetadata(path) then
            logger.warn("PDSL: não foi possível gravar os metadados de", path)
            changed = false
        end
    end
    if book then
        book.localProps = fresh
        self:save()
    end
    local cover_changed = with_cover and self:downloadCover(path, pub) or false
    if changed or cover_changed then self:refreshBookInfo(path) end
    return changed or cover_changed
end

--- Grava os metadados dos livros baixados antes desta versão do plugin, com o
--- que está guardado (sem rede). Roda uma vez.
function PDSL:backfillLocalMetadata()
    if self.s.local_meta_done then return end
    for path, b in pairs(self.s.books) do
        local pub = self.s.pubs[b.publicationId]
        if pub and not b.localProps and fileExists(path) then
            self:writeLocalMetadata(path, pub, nil, false)
        end
    end
    self.s.local_meta_done = true
    self:save()
end

--- Busca as publicações no servidor e atualiza metadados e capas de todos os
--- livros baixados.
function PDSL:refreshLibraryMetadata()
    local done, failed, seen = 0, 0, {}
    for path, b in pairs(self.s.books) do
        if fileExists(path) then
            local pub = seen[b.publicationId]
            if pub == nil then
                local ok, res, status = self:api():publication(b.publicationId)
                if status == 401 then return self:sessionExpired() end
                pub = ok and type(res) == "table" and res or false
                seen[b.publicationId] = pub
                if pub then self.s.pubs[pub.id] = pub end
            end
            if pub then
                self:writeLocalMetadata(path, pub, nil, true)
                done = done + 1
            else
                failed = failed + 1
            end
        end
    end
    self:save()
    return done, failed
end

function PDSL:openBook(path)
    if self.browser then self.browser.close_callback() end
    if self.ui.document then
        self.ui:switchDocument(path)
    else
        self.ui:openFile(path)
    end
end

--- GET /progress/{id}; nil se não houver ou se falhar.
function PDSL:fetchProgress(pub_id)
    local ok, res, status = self:api():getProgress(pub_id)
    if ok then return res end
    if status == 401 then self:sessionExpired() end
end

-- ------------------------------------------------------------------ Documento aberto

function PDSL:onReaderReady()
    self.book = nil
    self.dirty = false
    self.settled = false
    if not self:isLoggedIn() then return end
    local doc = self.ui.document
    local path = doc and doc.file
    if not path then return end

    local entry = self.s.books[path]
    if not entry then
        -- O arquivo pode ter sido movido: o vínculo também fica no .sdr do livro.
        entry = self.ui.doc_settings:readSetting("pdsl")
        if entry and entry.api == self.s.api then
            self.s.books[path] = entry
            self:save()
        else
            entry = nil
        end
    end
    if not entry then return end
    entry.api = self.s.api
    self.ui.doc_settings:saveSetting("pdsl", entry)

    self.book = entry
    self.book.path = path
    self.page_counts = {}
    if Core.isPaged(entry.mediaType) then
        self.page_counts[entry.fileId] = doc:getPageCount()
    else
        self.spine = nil -- lido sob demanda
    end
    -- Busca a posição de outros aparelhos depois que a tela do livro aparece.
    -- Até lá, mudanças de página são do próprio carregamento, não do leitor.
    UIManager:nextTick(function()
        pcall(self.pullPosition, self, false)
        self.settled = true
        local ok, err = pcall(self.annotations.sync, self.annotations, true)
        if not ok then logger.warn("PDSL: falha ao sincronizar anotações", err) end
    end)
end

function PDSL:publication()
    return self.book and self.s.pubs[self.book.publicationId]
end

function PDSL:openFileObject()
    local pub = self:publication()
    local f = pub and Core.findFile(pub, self.book.fileId)
    return f or {
        id = self.book.fileId, mediaType = self.book.mediaType,
        pages = self.book.pages, sha256 = self.book.fileSha256,
    }
end

-- EPUB: hrefs do spine, na ordem dos <DocFragment> do crengine.
function PDSL:getSpine()
    if self.spine then return self.spine end
    local doc = self.ui.document
    local ok, spine = pcall(function()
        local opf_path = Core.opfPathFromContainer(doc:getDocumentFileContent("META-INF/container.xml"))
        if not opf_path then return nil end
        return Core.spineFromOpf(doc:getDocumentFileContent(opf_path), opf_path)
    end)
    if ok and spine and #spine > 0 then
        self.spine = spine
    else
        logger.warn("PDSL: não consegui ler o spine do EPUB", spine)
        self.spine = {}
    end
    return self.spine
end

local function fragmentXPointer(n)
    return "/body/DocFragment[" .. n .. "]"
end

-- Posição vertical (y) do início do DocFragment n, ou nil.
function PDSL:fragmentY(n)
    local doc = self.ui.document
    for __, xp in ipairs({ fragmentXPointer(n), fragmentXPointer(n) .. "/body" }) do
        local ok, y = pcall(doc.getPosFromXPointer, doc, xp)
        if ok and type(y) == "number" then return y end
    end
end

-- Início e fim (y) do capítulo n no documento renderizado.
function PDSL:fragmentRange(n)
    local doc = self.ui.document
    local y0 = self:fragmentY(n)
    if not y0 then return nil end
    local y1 = self:fragmentY(n + 1) or doc.info.doc_height
    if not y1 or y1 <= y0 then return nil end
    return y0, y1
end

--- Localizador da posição atual (SPEC 6.2).
function PDSL:currentLocator()
    local doc = self.ui.document
    local file = self:openFileObject()
    if Core.isPaged(file.mediaType) then
        local page = self.ui.paging:getLastProgress()
        local pages = doc:getPageCount()
        if not page or page < 1 then return nil end
        local pub = self:publication()
        local seq = pub and Core.sequenceOf(pub, file) or { file }
        local progression = Core.pageProgression(seq, file.id, page, self.page_counts)
        return Core.pageLocator(progression, page, pages)
    end

    local xp = self.ui.rolling:getLastProgress() or doc:getXPointer()
    return self:epubLocatorAt(xp, self.ui.rolling:getLastPercent())
end

--- Localizador epub de um xpointer qualquer (posição atual, marcador, destaque).
function PDSL:epubLocatorAt(xp, progression)
    local doc = self.ui.document
    local n = Core.fragmentIndex(xp)
    local spine = self:getSpine()
    local href = n and spine[n]
    if not href then
        logger.warn("PDSL: posição sem capítulo conhecido", xp)
        return nil
    end
    local chapter = 0
    local y0, y1 = self:fragmentRange(n)
    local ok, y = pcall(doc.getPosFromXPointer, doc, xp)
    if y0 and ok and type(y) == "number" then
        chapter = (y - y0) / (y1 - y0)
        if not progression and doc.info.doc_height and doc.info.doc_height > 0 then
            progression = y / doc.info.doc_height
        end
    end
    return Core.epubLocator(progression or 0, href, chapter)
end

--- Xpointer no ponto `chapter_progression` do capítulo `href`, sem mudar a página.
function PDSL:xpointerAt(href, chapter_progression)
    local doc = self.ui.document
    local idx = Core.spineIndexOf(self:getSpine(), href)
    local y0, y1
    if idx then y0, y1 = self:fragmentRange(idx) end
    if not y0 then return nil end
    local y = y0 + Core.clamp01(chapter_progression or 0) * (y1 - y0)
    local saved = doc:getCurrentPos()
    doc:gotoPos(math.floor(y))
    local xp = doc:getXPointer()
    doc:gotoPos(saved)
    return xp
end

function PDSL:onPageUpdate()
    if not self.book or self.applying or not self.settled then return end
    self.dirty = true
    self.changed_at = os.time()
    if not self.push_scheduled then
        self.push_scheduled = true
        UIManager:scheduleIn(PUSH_DELAY, self.push_task)
    end
end

-- O crengine também emite PosUpdate no modo de rolagem.
PDSL.onPosUpdate = PDSL.onPageUpdate

function PDSL:onCloseDocument()
    UIManager:unschedule(self.push_task)
    self.push_scheduled = false
    self:pushPosition(false)
    self.annotations:onClose()
    self.book = nil
end

function PDSL:onSuspend()
    UIManager:unschedule(self.push_task)
    self.push_scheduled = false
    self:pushPosition(false)
    self.annotations:onClose()
end

function PDSL:onResume()
    if self.book then
        -- Ao acordar, o Wi-Fi pode demorar; NetworkConnected também chama pull.
        UIManager:scheduleIn(2, function() self:pullPosition(false) end)
    end
end

function PDSL:onNetworkConnected()
    if not self:isLoggedIn() then return end
    UIManager:nextTick(function()
        self:refreshDiscovery(false)
        self:flushPending(false)
        pcall(self.annotations.flushAll, self.annotations)
        if self.book then
            self:pullPosition(false)
            pcall(self.annotations.sync, self.annotations, true)
        end
        self.news:poll(false)
        self:scheduleAutoDownload(5)
    end)
end

function PDSL:onPDSLSyncNow()
    if not self.book then
        UIManager:show(InfoMessage:new{ text = _("Este livro não veio do servidor PDSL."), timeout = 3 })
        return true
    end
    NetworkMgr:runWhenOnline(function()
        if self.dirty then self:pushPosition(true) end
        self:pullPosition(true)
        local ok, err = pcall(self.annotations.sync, self.annotations, true)
        if not ok then logger.warn("PDSL: falha ao sincronizar anotações", err) end
    end)
    return true
end

-- ------------------------------------------------------------------ Enviar (SPEC 6.4 e 6.6)

--- Grava a posição atual como pendente e tenta enviar.
function PDSL:pushPosition(interactive)
    if not self.book or not self.dirty then return end
    local ok, locator = pcall(self.currentLocator, self)
    if not ok or not locator then
        logger.warn("PDSL: não consegui montar o localizador", locator)
        return
    end
    self.dirty = false
    local pub_id = self.book.publicationId
    local last = self.s.positions[pub_id]
    if last and last.fileId == self.book.fileId and Core.sameLocator(last.locator, locator) then
        -- Só re-renderização (fonte, margens): a posição não mudou de fato.
        if interactive then self:sendPending(pub_id, true) end
        return
    end
    local entry = {
        fileId = self.book.fileId,
        fileSha256 = self.book.fileSha256,
        locator = locator,
        readAt = Core.formatTime(self.changed_at or os.time()),
    }
    self.s.pending[pub_id] = entry
    self.s.positions[pub_id] = { readAt = entry.readAt, fileId = entry.fileId, locator = locator }
    self:save()
    if NetworkMgr:isOnline() then
        self:sendPending(pub_id, interactive)
    end
end

--- Envia o pendente de uma publicação. Devolve true se não sobrou nada.
function PDSL:sendPending(pub_id, interactive)
    local entry = self.s.pending[pub_id]
    if not entry then return true end
    local ok, res, status = self:api():putProgress(pub_id, entry)
    if ok then
        self.s.pending[pub_id] = nil
        self:save()
        if interactive then
            UIManager:show(Notification:new{ text = _("Posição enviada.") })
        end
        return true
    end
    if status == 409 and type(res) == "table" then
        -- Outro aparelho leu depois: a posição dele vale (SPEC 6.4, regra 2).
        self.s.pending[pub_id] = nil
        self:save()
        if self.book and self.book.publicationId == pub_id then
            self:applyRemote(res, interactive)
        else
            self.s.positions[pub_id] = { readAt = res.readAt, fileId = res.fileId, locator = res.locator }
        end
        return true
    end
    if status == 404 or status == 400 or status == 422 then
        -- Publicação ou arquivo removido do servidor: não adianta insistir.
        logger.warn("PDSL: progresso recusado", pub_id, status)
        self.s.pending[pub_id] = nil
        self:save()
        return true
    end
    if status == 401 then
        self:sessionExpired()
    elseif interactive then
        UIManager:show(InfoMessage:new{
            text = _("Não foi possível enviar a posição. Ela fica guardada e vai na próxima conexão.") ..
                "\n\n" .. Api.errorText(res, status),
        })
    end
    return false
end

function PDSL:flushPending(interactive)
    if not self:isLoggedIn() then return end
    local sent, failed = 0, 0
    local ids = {}
    for id in pairs(self.s.pending) do table.insert(ids, id) end
    for __, id in ipairs(ids) do
        if self:sendPending(id, false) then sent = sent + 1 else failed = failed + 1 end
        if not self.s.token then return end
    end
    if interactive then
        UIManager:show(InfoMessage:new{
            text = failed == 0 and T(_("%1 posição(ões) enviada(s)."), sent)
                or T(_("%1 enviada(s), %2 com erro."), sent, failed),
            timeout = 3,
        })
    end
end

--- SPEC 4.9: ao terminar um volume de uma série, oferecer o próximo.
function PDSL:offerNextVolume(pub, file)
    local sid = pub.series and pub.series.id
    if not sid or not Core.hasFeature(self.s.features, "series") or not NetworkMgr:isOnline() then return end
    local ok, vols = self:api():seriesVolumes(sid)
    if not ok then return end
    local nxt = Core.nextVolume(Core.sortVolumes(vols), pub.id)
    if not nxt then return end
    local label = nxt.title or "?"
    if nxt.series and nxt.series.position then label = T(_("volume %1"), nxt.series.position) .. " — " .. label end
    UIManager:show(ConfirmBox:new{
        text = T(_("Fim deste volume. Abrir o próximo da série (%1)?"), label),
        ok_text = _("Abrir"),
        ok_callback = function()
            NetworkMgr:runWhenOnline(function() self:openPublicationFile(nxt.id, file.mediaType) end)
        end,
    })
    return true
end

--- Abre (baixando se preciso) um arquivo da publicação, de preferência no formato dado.
function PDSL:openPublicationFile(pub_id, prefer_media_type, file_id)
    local ok, pub, status = self:api():publication(pub_id)
    if not ok then
        UIManager:show(InfoMessage:new{ text = _("Não foi possível abrir a publicação.") .. "\n\n" .. Api.errorText(pub, status) })
        return
    end
    self:rememberPublication(pub)
    local chosen
    for __, f in ipairs(pub.files or {}) do
        if Core.isSupported(f.mediaType) then
            if file_id and f.id == file_id then chosen = f break end
            if not chosen or (f.mediaType == prefer_media_type and chosen.mediaType ~= prefer_media_type)
                or (f.part and chosen.part and f.mediaType == chosen.mediaType and f.part.index < chosen.part.index) then
                chosen = f
            end
        end
    end
    if not chosen then return end
    local path = self:localPath(chosen.id)
    if not path then
        local info = InfoMessage:new{ text = T(_("Baixando %1…"), pub.title or "") }
        UIManager:show(info)
        UIManager:forceRePaint()
        local dok, res, dstatus = self:downloadFile(pub, chosen)
        UIManager:close(info)
        if not dok then
            UIManager:show(InfoMessage:new{ text = _("Falha no download.") .. "\n\n" .. Api.errorText(res, dstatus) })
            return
        end
        path = res
    end
    self:openBook(path)
end

--- Lista as anotações que não estão desenhadas neste arquivo (SPEC 7.7).
function PDSL:showOtherAnnotations()
    local list = self.annotations:otherAnnotations()
    local pub = self:publication()
    local lines = {}
    local KIND = { bookmark = _("Marcador"), highlight = _("Destaque"), note = _("Nota") }
    for __, a in ipairs(list) do
        local where = ""
        local f = pub and Core.findFile(pub, a.fileId)
        if f then where = " · " .. Core.fileLabel(f) end
        local pct = a.locator and math.floor((a.locator.progression or 0) * 100 + 0.5) or 0
        local line = string.format("%s · %d%%%s", KIND[a.kind] or a.kind, pct, where)
        local text = a.locator and a.locator.text and a.locator.text.highlight
        if text then line = line .. "\n“" .. Core.utf8Cut(text, 300) .. "”" end
        if a.note then line = line .. "\n" .. _("Nota:") .. " " .. Core.utf8Cut(a.note, 500) end
        lines[#lines + 1] = line
    end
    UIManager:show(require("ui/widget/textviewer"):new{
        title = _("Anotações de outros arquivos"),
        text = _("Feitas em outro formato ou num trecho que não foi encontrado neste arquivo. Ficam só nesta lista.") ..
            "\n\n" .. table.concat(lines, "\n\n"),
    })
end

-- ------------------------------------------------------------------ Receber (SPEC 6.5 e 6.7)

function PDSL:pullPosition(interactive)
    if not self.book or not self:isLoggedIn() then return end
    if not NetworkMgr:isOnline() then return end
    local now = os.time()
    if not interactive and now - self.pull_at < PULL_DEBOUNCE then return end
    self.pull_at = now

    local pub_id = self.book.publicationId
    -- Atualiza o cache da publicação (partes novas, sha256 novo).
    local pok, pub = self:api():publication(pub_id)
    if pok and type(pub) == "table" then
        local before = self.s.pubs[pub_id]
        self:rememberPublication(pub)
        if not before or before.updatedAt ~= pub.updatedAt then
            self:writeLocalMetadata(self.book.path, pub, nil, false)
        end
    end

    local ok, res, status = self:api():getProgress(pub_id)
    if not ok then
        if status == 401 then return self:sessionExpired() end
        if interactive then
            UIManager:show(InfoMessage:new{
                text = status == 404 and _("Ainda não há posição salva no servidor.")
                    or (_("Não foi possível buscar a posição.") .. "\n\n" .. Api.errorText(res, status)),
                timeout = 3,
            })
        end
        -- Nada no servidor: se temos posição local pendente, ela sobe agora.
        if status == 404 then self:sendPending(pub_id, false) end
        return
    end
    self:applyRemote(res, interactive)
end

--- Aplica um progresso do servidor se ele for mais novo que o local.
function PDSL:applyRemote(progress, interactive)
    local pub_id = self.book.publicationId
    local mine = self.s.pending[pub_id] or self.s.positions[pub_id]
    local local_read_at = mine and mine.readAt
    if self.dirty and self.changed_at then
        local_read_at = Core.formatTime(self.changed_at)
    end
    if local_read_at and not Core.isNewer(progress.readAt, local_read_at) then
        -- A posição daqui é igual ou mais nova: garante que ela foi enviada.
        if self.dirty then self:pushPosition(false) else self:sendPending(pub_id, false) end
        if interactive then
            UIManager:show(Notification:new{ text = _("A posição já está sincronizada.") })
        end
        return
    end

    self.s.pending[pub_id] = nil
    self.s.positions[pub_id] = { readAt = progress.readAt, fileId = progress.fileId, locator = progress.locator }
    self:save()

    local pub = self:publication() or { id = pub_id, files = {} }
    local plan = Core.planRestore(pub, self:openFileObject(), progress, self.page_counts)
    logger.dbg("PDSL: plano de restauração", plan.kind)
    if plan.kind == "none" then return end

    if plan.kind == "other_part" then
        local path = self:localPath(plan.file.id)
        local label = Core.fileLabel(plan.file)
        if path then
            UIManager:show(ConfirmBox:new{
                text = T(_("Em outro aparelho você está em %1. Abrir essa parte?"), label),
                ok_text = _("Abrir"),
                ok_callback = function() self:openBook(path) end,
            })
        else
            UIManager:show(InfoMessage:new{
                text = T(_("Em outro aparelho você está em %1, que ainda não foi baixada. Baixe pelo catálogo."), label),
            })
        end
        return
    end

    self.applying = true
    local ok, err = pcall(self.gotoPlan, self, plan)
    self.applying = false
    self.dirty = false
    if not ok then
        logger.warn("PDSL: falha ao ir para a posição", err)
        return
    end
    UIManager:show(Notification:new{
        text = T(_("Posição sincronizada: %1%"), math.floor((progress.locator.progression or 0) * 100 + 0.5)),
    })
end

function PDSL:gotoPlan(plan)
    if plan.page then
        self.ui:handleEvent(Event:new("GotoPage", plan.page))
        return
    end
    if plan.href then
        -- Converte a altura num xpointer e navega por ele, como faz o próprio leitor.
        local xp = self:xpointerAt(plan.href, plan.chapterProgression)
        if xp then
            self.ui:handleEvent(Event:new("GotoXPointer", xp))
            return
        end
    end
    -- Plano B: só a fração da publicação.
    self.ui:handleEvent(Event:new("GotoPercent", Core.clamp01(plan.progression or 0) * 100))
end

-- SPEC 4.5: ao terminar uma parte, oferecer a próxima.
function PDSL:onEndOfBook()
    if not self.book then return end
    local pub = self:publication()
    local file = self:openFileObject()
    if not pub then return end
    local next_file
    if file.part then
        local seq = Core.sequenceOf(pub, file)
        for i, f in ipairs(seq) do
            if f.id == file.id then next_file = seq[i + 1] break end
        end
    end
    if not next_file then
        return self:offerNextVolume(pub, file)
    end
    local path = self:localPath(next_file.id)
    if path then
        UIManager:show(ConfirmBox:new{
            text = T(_("Fim desta parte. Abrir %1?"), Core.fileLabel(next_file)),
            ok_text = _("Abrir"),
            ok_callback = function() self:openBook(path) end,
        })
    else
        UIManager:show(ConfirmBox:new{
            text = T(_("Fim desta parte. Baixar e abrir %1?"), Core.fileLabel(next_file)),
            ok_text = _("Baixar"),
            ok_callback = function()
                NetworkMgr:runWhenOnline(function()
                    local info = InfoMessage:new{ text = _("Baixando…") }
                    UIManager:show(info)
                    UIManager:forceRePaint()
                    local ok, res, status = self:downloadFile(pub, next_file)
                    UIManager:close(info)
                    if ok then
                        self:openBook(res)
                    else
                        UIManager:show(InfoMessage:new{ text = _("Falha no download.") .. "\n\n" .. Api.errorText(res, status) })
                    end
                end)
            end,
        })
    end
    return true
end

return PDSL
