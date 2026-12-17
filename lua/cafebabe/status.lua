--- What the server is doing, for the statusline and :Cafebabe status.
local config = require("cafebabe.config")
local server = require("cafebabe.server")

local M = {}

local progress = {} ---@type table<integer, table<string|integer, {title: string, message: string?}>> client -> token -> work
local waiting = {} ---@type table<integer, table<integer, integer>> client -> request -> start time in ms
local opened = {} ---@type table<integer, integer> buffer -> time its filetype was set
local stopped ---@type string? how the server died, unless it was asked to stop
local SLOW = 500

local HL = { ready = "CafebabePassed", busy = "CafebabeRunning", error = "CafebabeFailed", off = "CafebabeSkipped" }
local FRAMES = { "⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏" }

local function refresh()
  vim.schedule(function()
    if package.loaded.lualine then pcall(require("lualine").refresh) else vim.cmd("redrawstatus") end
  end)
end

local function relevant(buf)
  local ft, name = vim.bo[buf].filetype, vim.api.nvim_buf_get_name(buf)
  if vim.bo[buf].buftype ~= "" or name == "" then return false end
  if ft == "java" or ft == "groovy" then return true end
  if ft == "xml" then return vim.fs.basename(name) == "pom.xml" end
  return (ft == "yaml" or ft == "jproperties") and server.is_spring_config(name)
end

--- State of the server for a buffer, or nil where it has no business.
---@return {state: "ready"|"busy"|"error"|"off", text: string, hint: string?}?
function M.get(buf)
  buf = (buf == nil or buf == 0) and vim.api.nvim_get_current_buf() or buf
  if not relevant(buf) then return end
  local c = vim.lsp.get_clients({ name = "cafebabe", bufnr = buf })[1]
  if not c then
    if not server.built() then return { state = "error", text = "not built", hint = "Run :Lazy build nvim-cafebabe" } end
    if not server.java_home() then return { state = "error", text = "no JDK 21", hint = "Install JDK 21 or newer, or set server.java_home" } end
    if stopped then return { state = "error", text = "stopped", hint = "The server ended with " .. stopped .. ". See :Cafebabe log, then run :Cafebabe restart" } end
    if vim.uv.now() - (opened[buf] or 0) < 2000 then return { state = "busy", text = "starting" } end
    return { state = "off", text = "not attached", hint = "Run :Cafebabe restart; if that does not help, see :Cafebabe log" }
  end
  for _, w in pairs(progress[c.id] or {}) do return { state = "busy", text = w.message or w.title } end
  local p = server.projects[c.config.root_dir]
  if not c.initialized or not p then return { state = "busy", text = "starting" } end
  if p.error and p.error ~= vim.NIL then return { state = "error", text = "import failed", hint = p.error } end
  local now = vim.uv.now()
  for _, t in pairs(waiting[c.id] or {}) do
    if now - t >= SLOW then return { state = "busy", text = "working" } end
  end
  return { state = "ready", text = "ready" }
end

--- Text for any statusline; empty in unrelated buffers.
function M.text()
  local s = M.get(0)
  if not s then return "" end
  local icon = s.state == "busy" and FRAMES[math.floor(vim.uv.now() / 100) % #FRAMES + 1] or ({ ready = "✓", error = "✗", off = "○" })[s.state]
  local text = s.text
  if vim.fn.strchars(text) > 40 then text = vim.fn.strcharpart(text, 0, 39) .. "…" end
  return icon .. " cafebabe" .. (s.state == "ready" and "" or ": " .. text)
end

local function color()
  local s = M.get(0)
  return s and HL[s.state]
end

--- Adds the component to lualine, keeping everything that is configured already.
local function lualine()
  local ok, l = pcall(require, "lualine")
  if not ok then return end
  local o = l.get_config()
  for _, section in pairs(o.sections or {}) do
    for _, x in ipairs(section) do if type(x) == "table" and x[1] == M.text then return end end
  end
  o.sections = o.sections or {}
  o.sections.lualine_x = o.sections.lualine_x or {}
  table.insert(o.sections.lualine_x, 1, { M.text, color = color, cond = function() return relevant(vim.api.nvim_get_current_buf()) end, on_click = function() M.show() end })
  l.setup(o)
end

--- Details in a message, for :Cafebabe status.
function M.show()
  local s = M.get(0)
  if not s then return require("cafebabe.ui").notify("cafebabe is not used for this file") end
  local c = vim.lsp.get_clients({ name = "cafebabe", bufnr = 0 })[1]
  local p = c and server.projects[c.config.root_dir]
  local lines = { (s.text:gsub("^%l", string.upper)) }
  if s.hint then lines[#lines + 1] = s.hint end
  if c then lines[#lines + 1] = "Root: " .. vim.fn.fnamemodify(c.config.root_dir, ":~") end
  if p then lines[#lines + 1] = ("%s, %d module%s%s"):format(p.maven and (p.tool == "gradle" and "Gradle " or "Maven ") .. (type(p.mavenVersion) == "string" and p.mavenVersion or "") or p.tool == "plain" and ("No build tool, %d jars"):format(p.modules[1] and p.modules[1].jars or 0) or "Not imported yet", #p.modules, #p.modules == 1 and "" or "s", type(p.jdk) == "table" and ", JDK " .. p.jdk.version or "") end
  require("cafebabe.ui").notify(table.concat(lines, "\n"), s.state == "error" and vim.log.levels.ERROR or s.state == "off" and vim.log.levels.WARN or vim.log.levels.INFO)
end

--- Called when the server process ends.
function M.exited(code, signal, client)
  progress[client], waiting[client] = nil, nil
  -- 143 is how a JVM reports SIGTERM, which Neovim uses to stop servers.
  local asked = signal == 15 or signal == 0 and (code == 0 or code == 143)
  stopped = not asked and (signal ~= 0 and "signal " .. signal or "code " .. code) or nil
  refresh()
end

function M.setup(group)
  local function ours(e)
    local c = vim.lsp.get_client_by_id(e.data.client_id)
    return c and c.name == "cafebabe" and c
  end
  local function on(event, f, pattern) vim.api.nvim_create_autocmd(event, { group = group, callback = f, pattern = pattern }) end
  on("FileType", function(e) opened[e.buf] = vim.uv.now() vim.defer_fn(refresh, 2100) end, { "java", "groovy", "xml", "yaml", "jproperties" })
  on("BufWipeout", function(e) opened[e.buf] = nil end)
  on("LspAttach", function(e) if ours(e) then stopped = nil refresh() end end)
  on("User", refresh, "CafebabeProject")
  on("LspProgress", function(e)
    local c = ours(e)
    if not c then return end
    local v, token = e.data.params.value, e.data.params.token
    local work = progress[c.id] or {}
    progress[c.id] = work
    if v.kind == "end" then work[token] = nil else work[token] = { title = v.title or (work[token] or {}).title or "working", message = v.message } end
    refresh()
  end)
  on("LspRequest", function(e)
    local c = ours(e)
    if not c then return end
    local w = waiting[c.id] or {}
    waiting[c.id] = w
    local id = e.data.request_id
    if e.data.request.type == "pending" then
      w[id] = vim.uv.now()
      vim.defer_fn(function() if w[id] then refresh() end end, SLOW + 20)
    elseif w[id] then
      local slow = vim.uv.now() - w[id] >= SLOW
      w[id] = nil
      if slow then refresh() end
    end
  end)
  if not config.statusline then return end
  if package.loaded.lualine then
    vim.schedule(lualine)
  else
    on("User", function(e) if e.data == "lualine.nvim" then vim.schedule(lualine) end end, "LazyLoad")
  end
end

return M
