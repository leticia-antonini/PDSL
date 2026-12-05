-- Mini framework de testes, para não depender de busted no aparelho ou no CI.
local M = { passed = 0, failed = 0 }

local function show(v)
    if type(v) == "string" then return string.format("%q", v) end
    return tostring(v)
end

function M.eq(actual, expected, msg)
    if actual ~= expected then
        error((msg and (msg .. ": ") or "") .. "esperado " .. show(expected) .. ", veio " .. show(actual), 2)
    end
end

function M.ok(v, msg)
    if not v then error(msg or "esperado verdadeiro", 2) end
end

function M.test(name, fn)
    local ok, err = pcall(fn)
    if ok then
        M.passed = M.passed + 1
        print("ok    " .. name)
    else
        M.failed = M.failed + 1
        print("FALHA " .. name .. "\n      " .. tostring(err))
    end
end

function M.done()
    print(string.format("\n%d ok, %d falha(s)", M.passed, M.failed))
    os.exit(M.failed == 0 and 0 or 1)
end

return M
