--- Pickers for Spring beans and HTTP endpoints.
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

local function pick(method, title, format)
  server.request(method, vim.empty_dict(), function(list)
    if not list or #list == 0 then return ui.notify("No " .. title:lower() .. " found", vim.log.levels.WARN) end
    local width = 0
    for _, x in ipairs(list) do width = math.max(width, #format(x)[1]) end
    vim.ui.select(list, {
      prompt = title,
      kind = "cafebabe",
      format_item = function(x)
        local f = format(x)
        return f[1] .. (" "):rep(width - #f[1] + 2) .. f[2]
      end,
    }, function(x)
      if not x then return end
      ui.open(vim.uri_to_fname(x.location.uri), x.location.range.start.line + 1, x.location.range.start.character)
    end)
  end)
end

function M.endpoints()
  pick("cafebabe/endpoints", "Endpoints", function(e) return { ("%-8s %s"):format(#e.method > 12 and "ANY" or e.method, e.path), e.handler } end)
end

function M.beans()
  pick("cafebabe/beans", "Beans", function(b) return { b.name, b.type .. (b.primary and "  primary" or "") .. (b.conditional and "  conditional" or "") } end)
end

return M
