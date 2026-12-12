--- Building, problems in the quickfix list, hot swap, running main classes.
local config = require("cafebabe.config")
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

--- Shows compiler problems; returns true when there were errors.
function M.problems(r)
  local items = {}
  for _, p in ipairs(r.problems or {}) do
    items[#items + 1] = {
      filename = p.file, lnum = p.line + 1, col = p.col + 1, end_lnum = p.endLine + 1, end_col = p.endCol + 1,
      text = (p.file and "" or "[" .. p.module .. "] ") .. p.message:gsub("%s*\n%s*", "; "), type = p.severity == "error" and "E" or "W",
    }
  end
  if #items == 0 and vim.fn.getqflist({ title = 0 }).title ~= "cafebabe build" then return not r.ok end
  vim.fn.setqflist({}, " ", { title = "cafebabe build", items = items })
  if not r.ok then
    local w = vim.api.nvim_get_current_win()
    vim.cmd("botright copen")
    vim.api.nvim_set_current_win(w)
  elseif #items == 0 then
    vim.cmd("cclose")
  end
  return not r.ok
end

--- opts: {all, full, quiet}; cb(result) after success
function M.build(opts, cb)
  opts = opts or {}
  vim.cmd("silent! wall")
  local t = vim.uv.hrtime()
  local p = { full = opts.full or false }
  if not opts.all then p.file = vim.api.nvim_buf_get_name(0) end
  server.request("cafebabe/build", p, function(r)
    if M.problems(r) then return ui.notify("Build failed", vim.log.levels.ERROR) end
    if not opts.quiet then
      ui.notify(r.compiled == 0 and "Everything is up to date" or ("Compiled %d files in %.1f s"):format(r.compiled, (vim.uv.hrtime() - t) / 1e9))
    end
    if cb then cb(r) end
  end)
end

local pending = {} -- classes compiled since the last swap

--- Compiles and replaces changed classes in the running debug session.
function M.hotswap(quiet)
  local ok, dap = pcall(require, "dap")
  local session = ok and dap.session()
  if not session or session.config.type ~= "cafebabe" then
    if not quiet then ui.notify("No debug session", vim.log.levels.WARN) end
    return
  end
  M.build({ quiet = true }, function(r)
    vim.list_extend(pending, r.changed or {})
    if #pending == 0 then return end
    local classes = pending
    pending = {}
    session:request("redefineClasses", { classes = classes }, function(err, res)
      if err then return ui.notify("Hot swap failed: " .. tostring(err.message or err), vim.log.levels.WARN) end
      ui.notify(("Reloaded %d classes"):format(res.redefined))
    end)
  end)
end

local last ---@type table?

local function launch(main, debug_, args, cb)
  last = { main = main, debug = debug_, args = args }
  vim.cmd("silent! wall")
  server.request("cafebabe/main", { class = main.class, module = main.module, test = main.test, debug = debug_, args = args }, function(r)
    if not r.ok then
      M.problems(r.build)
      return ui.notify("Build failed", vim.log.levels.ERROR)
    end
    M.problems({ ok = true, problems = {} })
    local panel = config.debug.ui and require("cafebabe.debugger")
    if debug_ and panel then
      panel.prepare("main", main.class:gsub("^.*%.", ""))
      local _, buf = ui.terminal("run", r.cmd, { cwd = r.cwd, env = r.env, title = main.class, window = panel.console_window })
      panel.use_terminal(buf)
    else
      if panel then panel.close() end
      ui.terminal("run", r.cmd, { cwd = r.cwd, env = r.env, title = main.class })
    end
    if cb then cb(r.port)
    elseif debug_ then require("cafebabe.dap").attach(r.port, main.class, true) end
  end)
end

--- Picks a main class, preferring the current file's.
function M.pick_main(cb)
  server.request("cafebabe/mains", { uri = vim.uri_from_bufnr(0) }, function(own)
    if own and #own == 1 then return cb(own[1]) end
    server.request("cafebabe/mains", vim.empty_dict(), function(all)
      if not all or #all == 0 then return ui.notify("No main class in this project", vim.log.levels.WARN) end
      if #all == 1 then return cb(all[1]) end
      vim.ui.select(all, { prompt = "Main class", format_item = function(m) return m.class .. "  (" .. m.module:gsub("^.*:", "") .. ")" end }, function(m) if m then cb(m) end end)
    end)
  end)
end

--- opts: {debug, args (string list), last, on_port}
function M.run(opts)
  opts = opts or {}
  if opts.last and last then return launch(last.main, opts.debug == nil and last.debug or opts.debug, last.args, opts.on_port) end
  M.pick_main(function(m) launch(m, opts.debug or false, opts.args or {}, opts.on_port) end)
end

return M
