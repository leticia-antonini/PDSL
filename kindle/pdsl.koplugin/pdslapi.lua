--[[--
Cliente HTTP do PDSL (SPEC seções 2 a 6). Síncrono: as chamadas bloqueiam até
a resposta, com timeouts curtos. Usa o LuaSocket/LuaSec que o KOReader já traz.

Todas as funções devolvem `ok, resultado_ou_erro, status`.

@module pdslapi
]]

local http = require("socket.http")
local ltn12 = require("ltn12")
local JSON = require("json")

local ok_su, socketutil = pcall(require, "socketutil")
if not ok_su then socketutil = nil end

local Core = require("pdslcore")

local Api = {}
Api.__index = Api

Api.CLIENT = "PDSL-KOReader/0.2"

local function decode(body)
    if not body or body == "" then return nil end
    local ok, res = pcall(JSON.decode, body, JSON.decode.simple)
    if ok then return res end
end

local function setTimeout(kind)
    if not socketutil then return end
    if kind == "file" then
        socketutil:set_timeout(socketutil.FILE_BLOCK_TIMEOUT, socketutil.FILE_TOTAL_TIMEOUT)
    elseif kind == "short" then
        socketutil:set_timeout(5, 15)
    else
        socketutil:set_timeout(socketutil.LARGE_BLOCK_TIMEOUT, socketutil.LARGE_TOTAL_TIMEOUT)
    end
end

local function resetTimeout()
    if socketutil then socketutil:reset_timeout() end
end

--- Cria um cliente. `opts.api` é a URL base (campo `api` da descoberta);
--- `opts.token` é o token do dispositivo, se já houver login.
function Api:new(opts)
    local o = setmetatable({}, self)
    o.api = opts.api
    o.token = opts.token
    return o
end

--- Mensagem legível de um erro (problem+json ou falha de rede).
function Api.errorText(err, status)
    if type(err) == "table" then
        return err.detail or err.title or ("HTTP " .. tostring(status))
    end
    if status == nil then
        return "Sem conexão com o servidor" .. (err and (" (" .. tostring(err) .. ")") or "")
    end
    return tostring(err or ("HTTP " .. tostring(status)))
end

--[[--
Faz uma requisição. `req.path` é relativo à api (ou URL absoluta).
`req.body` (tabela) vira JSON. `req.sink` recebe o corpo cru (downloads).
]]
function Api:request(req)
    local url = req.url or Core.resolveHref(self.api, req.path)
    local headers = {
        ["Accept"] = req.accept or "application/json",
        ["Accept-Encoding"] = "identity",
        ["User-Agent"] = Api.CLIENT,
    }
    if self.token and not req.no_auth then
        headers["Authorization"] = "Bearer " .. self.token
    end
    local source
    if req.body then
        local payload = JSON.encode(req.body)
        headers["Content-Type"] = "application/json"
        headers["Content-Length"] = tostring(#payload)
        source = ltn12.source.string(payload)
    end
    local chunks = {}
    setTimeout(req.timeout)
    local ok, r1, code, resp_headers = pcall(http.request, {
        url = url,
        method = req.method or "GET",
        headers = headers,
        source = source,
        sink = req.sink or ltn12.sink.table(chunks),
        redirect = (req.method or "GET") == "GET",
    })
    resetTimeout()
    if not ok then
        return false, r1, nil
    end
    if r1 == nil then
        -- LuaSocket devolve nil, mensagem em caso de erro de rede.
        return false, code, nil
    end
    local body = table.concat(chunks)
    if type(code) ~= "number" then
        return false, tostring(code), nil
    end
    if code >= 200 and code < 300 then
        return true, req.sink and true or decode(body), code, resp_headers
    end
    return false, decode(body) or body, code, resp_headers
end

-- ------------------------------------------------------------------ Descoberta (2)

--- Normaliza o endereço digitado pelo usuário e busca /.well-known/pdsl.
function Api.discover(address)
    address = (address or ""):gsub("^%s+", ""):gsub("%s+$", ""):gsub("/+$", "")
    if address == "" then return false, "Endereço vazio" end
    if not address:match("^https?://") then
        address = "http://" .. address
    end
    local client = Api:new{ api = address }
    local ok, res, status = client:request{ url = address .. "/.well-known/pdsl", no_auth = true, timeout = "short" }
    if not ok then return false, res, status end
    if type(res) ~= "table" or not res.api then
        return false, "Isso não parece um servidor PDSL", status
    end
    -- `api` pode vir relativo em servidores atrás de proxy mal configurado.
    if not res.api:match("^https?://") then
        res.api = Core.resolveHref(address, res.api)
    end
    return true, res, status
end

-- ------------------------------------------------------------------ Contas (3)

function Api:login(username, password, device_name)
    local ok, res, status = self:request{
        method = "POST", path = "/sessions", no_auth = true, timeout = "short",
        body = {
            username = username,
            password = password,
            device = { name = device_name, client = Api.CLIENT },
        },
    }
    if ok and type(res) == "table" and res.token then
        self.token = res.token
    end
    return ok, res, status
end

function Api:logout()
    return self:request{ method = "DELETE", path = "/sessions/current", timeout = "short" }
end

-- ------------------------------------------------------------------ Catálogo (4)

function Api:feed(href)
    return self:request{ path = href or "/catalog" }
end

function Api:search(query)
    return self:searchWith{ q = query }
end

--- Busca com filtros (SPEC 4.3). `filters` segue Core.searchParams.
function Api:searchWith(filters)
    local qs = Core.queryString(Core.searchParams(filters))
    return self:request{ path = "/catalog/search" .. (qs ~= "" and ("?" .. qs) or "") }
end

--- true se o erro é de cursor inválido ou expirado (SPEC 4.2).
function Api.isInvalidCursor(err, status)
    return status == 400 and type(err) == "table" and type(err.type) == "string"
        and err.type:match("invalid%-cursor$") ~= nil
end

--[[--
Segue `page.next` até o fim e junta os itens de `key`, sem repetir `id`.
Cursor inválido no meio recomeça da primeira página uma vez (SPEC 4.2).
Devolve ok, itens, primeira_resposta (com `until`, `deleted`), status.
]]
function Api:all(path, key, max_pages)
    max_pages = max_pages or 50
    for attempt = 1, 2 do
        local items, seen, first = {}, {}, nil
        local href, pages = path, 0
        local failed, ferr, fstatus
        while href and pages < max_pages do
            local ok, res, status = self:request{ path = href }
            if not ok then
                failed, ferr, fstatus = true, res, status
                break
            end
            first = first or res
            for __, it in ipairs(res[key] or {}) do
                local id = it.id or it.publicationId
                if not id or not seen[id] then
                    if id then seen[id] = true end
                    items[#items + 1] = it
                end
            end
            href = res.page and res.page.next or nil
            pages = pages + 1
        end
        if not failed then return true, items, first end
        if not (attempt == 1 and Api.isInvalidCursor(ferr, fstatus) and pages > 0) then
            return false, ferr, fstatus
        end
    end
end

function Api:publication(id)
    return self:request{ path = "/publications/" .. id }
end

--- Baixa um arquivo para `local_path` (grava num .part e renomeia no fim).
function Api:download(href, local_path)
    local tmp = local_path .. ".part"
    local fh, err = io.open(tmp, "wb")
    if not fh then return false, err end
    local ok, res, status = self:request{
        path = href, accept = "*/*", timeout = "file",
        sink = ltn12.sink.file(fh),
    }
    if not ok then
        os.remove(tmp)
        return false, res, status
    end
    os.remove(local_path)
    local renamed, rerr = os.rename(tmp, local_path)
    if not renamed then
        os.remove(tmp)
        return false, rerr
    end
    return true, local_path, status
end

-- ------------------------------------------------------------------ Progresso (6)

function Api:getProgress(publication_id)
    return self:request{ path = "/progress/" .. publication_id, timeout = "short" }
end

--- PUT /progress. Em 409 devolve o progresso mais novo do servidor. O servidor
--- de referência manda um problem+json com ele em `current`; aceitamos também o
--- progresso direto no corpo, que é outra leitura possível da SPEC 6.4.
function Api:putProgress(publication_id, entry)
    local ok, res, status, headers = self:request{
        method = "PUT", path = "/progress/" .. publication_id, timeout = "short",
        body = {
            fileId = entry.fileId,
            fileSha256 = entry.fileSha256,
            locator = entry.locator,
            readAt = entry.readAt,
        },
    }
    if status == 409 and type(res) == "table" and type(res.current) == "table" then
        res = res.current
    end
    return ok, res, status, headers
end

function Api:progressSince(since)
    local path = "/progress"
    if since then path = path .. "?since=" .. Core.urlEncode(since) end
    return self:request{ path = path, timeout = "short" }
end

-- ------------------------------------------------------------------ Séries (4.9)

function Api:series(id)
    return self:request{ path = "/series/" .. id }
end

--- Todos os volumes de uma série, na ordem do servidor.
function Api:seriesVolumes(id)
    return self:all("/series/" .. id .. "/publications", "publications")
end

-- ------------------------------------------------------------------ Mudanças no catálogo (4.11)

--- Uma consulta completa (todas as páginas). Sem `since`, só devolve `until`.
--- Devolve ok, mudanças, until, status. 410 = histórico descartado.
function Api:catalogChanges(since)
    local path = "/catalog/changes"
    if since then path = path .. "?since=" .. Core.urlEncode(since) end
    local ok, items, first = self:all(path, "changes")
    if not ok then return false, items, nil, first end
    return true, items, first and first["until"]
end

-- ------------------------------------------------------------------ Anotações (7)

--- Anotações não apagadas de uma publicação (todas as páginas).
function Api:annotationsOf(publication_id)
    return self:all("/annotations?publicationId=" .. Core.urlEncode(publication_id), "annotations")
end

--- PUT /annotations/{id}. Em 409 devolve `current` (a versão do servidor).
function Api:putAnnotation(annotation)
    local body = {}
    for k, v in pairs(annotation) do
        if k ~= "deviceId" and k ~= "receivedAt" then body[k] = v end
    end
    local ok, res, status, headers = self:request{
        method = "PUT", path = "/annotations/" .. annotation.id, timeout = "short", body = body,
    }
    if status == 409 and type(res) == "table" and type(res.current) == "table" then
        res = res.current
    end
    return ok, res, status, headers
end

return Api
