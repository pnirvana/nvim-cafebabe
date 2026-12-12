--- Registers the built-in debug adapter with nvim-dap.
local server = require("cafebabe.server")

local M = {}

function M.setup()
  local dap = require("dap")
  require("cafebabe.debugger").setup()
  if dap.adapters.cafebabe then return dap end
  dap.adapters.cafebabe = function(cb, cfg)
    require("cafebabe.debugger").claim()
    local function connect()
      server.request("cafebabe/debug", vim.empty_dict(), function(r) cb({ type = "server", host = "127.0.0.1", port = r.port }) end)
    end
    if cfg.request == "launch" then
      -- "Debug main class" from the dap menu: start the JVM first.
      require("cafebabe.build").run({ debug = true, args = cfg.args, on_port = function(port) cfg.port = port connect() end })
    else
      connect()
    end
  end
  for _, ft in ipairs({ "java", "groovy" }) do
    dap.configurations[ft] = dap.configurations[ft] or {}
    vim.list_extend(dap.configurations[ft], {
      { type = "cafebabe", request = "launch", name = "Debug main class" },
      { type = "cafebabe", request = "attach", name = "Attach to a running JVM", hostName = "127.0.0.1", port = function()
        return tonumber(vim.fn.input("Debug port: ", "5005")) or dap.ABORT
      end },
    })
  end
  return dap
end

--- prepared: the debugger window knows already what is coming
function M.attach(port, name, prepared)
  local ok, dap = pcall(M.setup)
  if not ok then return vim.notify("Debugging needs nvim-dap", vim.log.levels.ERROR) end
  if not prepared then require("cafebabe.debugger").prepare("attach", name or "Port " .. port) end
  dap.run({ type = "cafebabe", request = "attach", name = name or "cafebabe", hostName = "127.0.0.1", port = port })
end

return M
