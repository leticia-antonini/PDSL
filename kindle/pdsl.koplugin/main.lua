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

local Api = require("pdslapi")
local Core = require("pdslcore")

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
    self:onDispatcherRegisterActions()
    self.ui.menu:registerToMainMenu(self)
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
        if self.book then
            table.insert(items, {
                text = _("Sincronizar posição agora"),
                callback = function() self:onPDSLSyncNow() end,
            })
        end
        table.insert(items, {
            text_func = function()
                local count = 0
                for __ in pairs(self.s.pending) do count = count + 1 end
                return T(_("Enviar posições pendentes (%1)"), count)
            end,
            enabled_func = function() return next(self.s.pending) ~= nil end,
            callback = function()
                NetworkMgr:runWhenOnline(function() self:flushPending(true) end)
            end,
            separator = true,
        })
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
    table.insert(items, {
        text = _("Pasta de download"),
        help_text = _("Onde os livros baixados do servidor são salvos."),
        callback = function() self:chooseDownloadDir() end,
    })
    return items
end

-- ------------------------------------------------------------------ Login (SPEC 2 e 3)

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
    end
    self.s.address = address
    self.s.api = disc.api
    self.s.server_name = disc.name
    self.s.features = disc.features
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

function PDSL:onPDSLShowCatalog()
    if not self:isLoggedIn() then
        self:showLogin()
        return true
    end
    NetworkMgr:runWhenOnline(function()
        local PDSLBrowser = require("pdslbrowser")
        self.browser = PDSLBrowser:new{
            plugin = self,
            close_callback = function()
                if self.browser then UIManager:close(self.browser) end
                self.browser = nil
            end,
        }
        UIManager:show(self.browser)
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
    self:save()
    return true, path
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
    local progression = self.ui.rolling:getLastPercent() or 0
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
    end
    return Core.epubLocator(progression, href, chapter)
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
    self.book = nil
end

function PDSL:onSuspend()
    UIManager:unschedule(self.push_task)
    self.push_scheduled = false
    self:pushPosition(false)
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
        self:flushPending(false)
        if self.book then self:pullPosition(false) end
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
    if pok and type(pub) == "table" then self:rememberPublication(pub) end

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
    local doc = self.ui.document
    if plan.page then
        self.ui:handleEvent(Event:new("GotoPage", plan.page))
        return
    end
    if plan.href then
        local idx = Core.spineIndexOf(self:getSpine(), plan.href)
        local y0, y1
        if idx then y0, y1 = self:fragmentRange(idx) end
        if y0 then
            local y = y0 + Core.clamp01(plan.chapterProgression or 0) * (y1 - y0)
            -- Converte a altura num xpointer e navega por ele, como faz o próprio leitor.
            local saved = doc:getCurrentPos()
            doc:gotoPos(math.floor(y))
            local xp = doc:getXPointer()
            doc:gotoPos(saved)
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
    if not pub or not file.part then return end
    local seq = Core.sequenceOf(pub, file)
    local next_file
    for i, f in ipairs(seq) do
        if f.id == file.id then next_file = seq[i + 1] break end
    end
    if not next_file then return end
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
