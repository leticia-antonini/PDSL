--[[
Imitações mínimas dos módulos do KOReader que o plugin usa, para rodar
main.lua, pdslannotations.lua e pdslnews.lua fora do aparelho. Não desenham
nada: só registram o que foi mostrado, para o teste conferir.
]]
local K = { shown = {}, scheduled = {}, events = {}, online = true }

local function widget(name)
    local W = {}
    W.__index = W
    function W:new(o)
        o = setmetatable(o or {}, self)
        o._widget = name
        if o.init then o:init() end
        return o
    end
    function W:extend(o)
        o = o or {}
        o.__index = o
        return setmetatable(o, { __index = self })
    end
    W.extend = W.extend
    function W:onShowKeyboard() end
    function W:getFields() return self._fields or {} end
    return W
end

local UIManager = {}
function UIManager:show(w) table.insert(K.shown, w) end
function UIManager:close(w) end
function UIManager:forceRePaint() end
function UIManager:setDirty() end
function UIManager:nextTick(f) f() end
function UIManager:scheduleIn(s, f) K.scheduled[f] = s end
function UIManager:unschedule(f) K.scheduled[f] = nil end

local settings_store = {}
local LuaSettings = {}
LuaSettings.__index = LuaSettings
function LuaSettings:open(path)
    settings_store[path] = settings_store[path] or {}
    return setmetatable({ data = settings_store[path], file = path }, self)
end
function LuaSettings:flush() end
function LuaSettings:readSetting(k, d) local v = self.data[k]; if v == nil then return d end return v end
function LuaSettings:saveSetting(k, v) self.data[k] = v end

local Event = {}
function Event:new(name, ...) return { name = name, args = { ... } } end

local preload = {
    ["ui/widget/confirmbox"] = widget("ConfirmBox"),
    ["ui/widget/infomessage"] = widget("InfoMessage"),
    ["ui/widget/notification"] = widget("Notification"),
    ["ui/widget/multiinputdialog"] = widget("MultiInputDialog"),
    ["ui/widget/inputdialog"] = widget("InputDialog"),
    ["ui/widget/buttondialog"] = widget("ButtonDialog"),
    ["ui/widget/textviewer"] = widget("TextViewer"),
    ["ui/widget/pathchooser"] = widget("PathChooser"),
    ["ui/widget/menu"] = widget("Menu"),
    ["ui/widget/container/widgetcontainer"] = widget("WidgetContainer"),
    ["ui/uimanager"] = UIManager,
    ["ui/event"] = Event,
    ["ui/network/manager"] = {
        isOnline = function() return K.online end,
        runWhenOnline = function(_, f) if K.online then f() end end,
    },
    ["device"] = { model = "KindlePaperWhite5", home_dir = os.getenv("TMPDIR_TEST") or "/tmp" },
    ["dispatcher"] = { registerAction = function() end },
    ["datastorage"] = {
        getSettingsDir = function() return "/settings" end,
        getDataDir = function() return os.getenv("TMPDIR_TEST") or "/tmp" end,
    },
    ["luasettings"] = LuaSettings,
    ["libs/libkoreader-lfs"] = {
        attributes = function(path, what)
            local f = io.open(path, "rb")
            if f then f:close(); return what == "mode" and "file" or { mode = "file" } end
            local ok = os.execute("test -d '" .. path .. "'")
            if ok == 0 or ok == true then return what == "mode" and "directory" or { mode = "directory" } end
        end,
    },
    ["logger"] = { warn = function(...) K.warns = (K.warns or 0) + 1; print("  [warn]", ...) end,
                   dbg = function() end, info = function() end, err = print },
    ["util"] = {
        trim = function(s) return (s:gsub("^%s+", ""):gsub("%s+$", "")) end,
        makePath = function(p) os.execute("mkdir -p '" .. p .. "'") end,
        getSafeFilename = function(name) return (name:gsub("[/\\:*?\"<>|]", "_")) end,
    },
    ["ffi/util"] = {
        template = function(s, ...)
            local args = { ... }
            return (s:gsub("%%(%d)", function(i) return tostring(args[tonumber(i)]) end))
        end,
    },
    ["gettext"] = function(s) return s end,
}
for name, mod in pairs(preload) do
    package.preload[name] = function() return mod end
end
_G.G_reader_settings = LuaSettings:open("/global")
_G.unpack = _G.unpack or table.unpack -- luacheck: ignore

K.UIManager = UIManager

--- Último widget mostrado de um tipo.
function K.last(name)
    for i = #K.shown, 1, -1 do
        if K.shown[i]._widget == name then return K.shown[i] end
    end
end

-- ------------------------------------------------------------------ Documento EPUB falso
--[[
Imita o crengine para um EPUB de N capítulos com 200 parágrafos cada:
  xpointer "/body/DocFragment[n]/body/p[k]/text().c"  <->  y = (n-1)*1000 + (k-1)*5 + c/100
]]
function K.epubDocument(file, chapters)
    local doc = { file = file, info = { doc_height = chapters * 1000, has_pages = false }, cur = 0 }
    local function xp(n, k, c) return string.format("/body/DocFragment[%d]/body/p[%d]/text().%d", n, k, c or 0) end
    local function parse(x)
        local n = tonumber(x:match("^/body/DocFragment%[(%d+)%]"))
        if not n then return nil end
        local k = tonumber(x:match("/p%[(%d+)%]")) or 1
        local c = tonumber(x:match("text%(%)%.(%d+)$")) or 0
        return (n - 1) * 1000 + (k - 1) * 5 + c / 100
    end
    function doc:getPosFromXPointer(x) return parse(x) end
    function doc:getXPointer()
        local n = math.floor(self.cur / 1000) + 1
        local k = math.floor((self.cur % 1000) / 5) + 1
        return xp(n, k)
    end
    function doc:gotoPos(y) self.cur = y end
    function doc:getCurrentPos() return self.cur end
    function doc:getPageCount() return chapters * 50 end
    function doc:getDocumentFileContent(path)
        local h = io.popen("unzip -p '" .. file .. "' '" .. path .. "' 2>/dev/null")
        local data = h:read("*a"); h:close()
        return data ~= "" and data or nil
    end
    function doc:findAllText(pattern)
        local hits = {}
        local k, n = pattern:match("^Parágrafo (%d+) do capítulo (%d+)%.")
        if k then
            k, n = tonumber(k) + 1, tonumber(n)
            hits[1] = { start = xp(n, k, 0), ["end"] = xp(n, k, #pattern) }
        end
        return hits
    end
    function doc:compareXPointers(a, b)
        local pa, pb = parse(a), parse(b)
        if not pa or not pb then return nil end
        if pb > pa then return 1 elseif pb < pa then return -1 end
        return 0
    end
    function doc:getSelectedWordContext() return "antes", "depois" end
    doc.xp = xp
    return doc
end

--- ReaderUI falso para um documento EPUB, com os módulos que o plugin toca.
function K.readerUI(doc)
    local ui = { document = doc, events = {} }
    ui.menu = { registerToMainMenu = function() end }
    ui.doc_settings = LuaSettings:open("/sdr/" .. doc.file)
    ui.toc = { getTocTitleByPage = function() return "Capítulo" end }
    ui.rolling = {
        getLastProgress = function() return doc:getXPointer() end,
        getLastPercent = function() return doc.cur / doc.info.doc_height end,
    }
    ui.annotation = { annotations = {} }
    function ui.annotation:addItem(item)
        table.insert(self.annotations, item)
        return #self.annotations
    end
    function ui:handleEvent(ev)
        table.insert(self.events, ev)
        if ev.name == "GotoXPointer" then
            doc.cur = doc:getPosFromXPointer(ev.args[1])
        elseif ev.name == "GotoPercent" then
            doc.cur = ev.args[1] / 100 * doc.info.doc_height
        end
    end
    function ui:switchDocument(path) self.switched_to = path end
    function ui:openFile(path) self.opened = path end
    return ui
end

return K
