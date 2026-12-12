--- Files of dependencies: which project they are shown for, and their sources.
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

--- Remembers the project in use, and hands a library file over to it: the same file may serve several projects.
function M.entered(buf)
  local attached = vim.lsp.get_clients({ name = "cafebabe", bufnr = buf })
  if not server.is_library(vim.fs.normalize(vim.api.nvim_buf_get_name(buf))) then
    if attached[1] then server.current = attached[1].config.root_dir end
    return
  end
  if not server.current then return end
  local want = vim.iter(vim.lsp.get_clients({ name = "cafebabe" })):find(function(c) return c.config.root_dir == server.current end)
  if not want or vim.lsp.buf_is_attached(buf, want.id) then return end
  for _, c in ipairs(attached) do vim.lsp.buf_detach_client(buf, c.id) end
  vim.lsp.buf_attach_client(buf, want.id)
end

--- Fetches the sources for the decompiled file in this buffer.
function M.download()
  server.request("cafebabe/downloadSources", { uri = vim.uri_from_bufnr(0) }, function(artifact)
    if artifact == "" then ui.notify("This is not a decompiled file of a dependency", vim.log.levels.WARN) end
  end)
end

--- Shows the source instead of a decompiled file, at the same declaration.
local function replace(buf, client)
  local wins = vim.fn.win_findbuf(buf)
  local cursor = wins[1] and vim.api.nvim_win_get_cursor(wins[1]) or { 1, 0 }
  local params = { textDocument = { uri = vim.uri_from_bufnr(buf) }, position = { line = cursor[1] - 1, character = cursor[2] } }
  client:request("cafebabe/attached", params, function(err, loc)
    if err or not loc or loc == vim.NIL or not vim.api.nvim_buf_is_valid(buf) then return end
    local new = vim.fn.bufadd(vim.uri_to_fname(loc.uri))
    vim.bo[new].buflisted = vim.bo[buf].buflisted
    for _, w in ipairs(vim.fn.win_findbuf(buf)) do
      vim.api.nvim_win_call(w, function()
        vim.cmd("keepalt buffer " .. new)
        pcall(vim.api.nvim_win_set_cursor, w, { loc.range.start.line + 1, loc.range.start.character })
        vim.cmd("normal! zvzz")
      end)
    end
    pcall(vim.api.nvim_buf_delete, buf, { force = true })
  end, buf)
end

---@param p { artifact: string, dir: string, ok: boolean, asked: boolean }
function M.downloaded(p, client_id)
  local client = vim.lsp.get_client_by_id(client_id)
  local open = vim.iter(vim.api.nvim_list_bufs()):filter(function(b)
    return vim.api.nvim_buf_is_loaded(b) and vim.startswith(vim.fs.normalize(vim.api.nvim_buf_get_name(b)), vim.fs.normalize(p.dir) .. "/")
  end):totable()
  if not p.ok then
    if p.asked or #open > 0 then ui.notify("No sources found for " .. p.artifact .. ", showing decompiled code", vim.log.levels.WARN) end
    return
  end
  for _, b in ipairs(open) do
    if client and vim.lsp.buf_is_attached(b, client_id) then replace(b, client) end
  end
  if #open > 0 then ui.notify("Showing the sources of " .. p.artifact) end
end

return M
