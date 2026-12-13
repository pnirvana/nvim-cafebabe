--- Windows, trees and stack trace links shared by the panels.
local config = require("cafebabe.config")

local M = {}

function M.notify(msg, level) vim.notify(msg, level or vim.log.levels.INFO, { title = "cafebabe" }) end

function M.highlights()
  for name, link in pairs({
    CafebabePassed = "DiagnosticOk", CafebabeFailed = "DiagnosticError", CafebabeSkipped = "DiagnosticHint",
    CafebabeRunning = "DiagnosticInfo", CafebabeRun = "DiagnosticOk", CafebabeMuted = "Comment", CafebabeTitle = "Title",
    CafebabeChanged = "DiagnosticWarn", CafebabeInline = "Comment",
  }) do
    vim.api.nvim_set_hl(0, name, { link = link, default = true })
  end
end

function M.scratch(ft)
  local b = vim.api.nvim_create_buf(false, true)
  vim.bo[b].bufhidden = "hide"
  vim.bo[b].filetype = ft
  vim.bo[b].modifiable = false
  return b
end

function M.window_options(win)
  for k, v in pairs({ number = false, relativenumber = false, signcolumn = "no", foldcolumn = "0", wrap = false, cursorline = true, winfixheight = true, spell = false, list = false, statuscolumn = "" }) do
    vim.api.nvim_set_option_value(k, v, { win = win, scope = "local" })
  end
end

--- Replaces the content; each line is a list of {text, highlight} chunks.
function M.render(buf, ns, lines)
  local text, marks = {}, {}
  for i, chunks in ipairs(lines) do
    local s = ""
    for _, c in ipairs(chunks) do
      local t = c[1]:gsub("\n", " ")
      if c[2] then marks[#marks + 1] = { i - 1, #s, #s + #t, c[2] } end
      s = s .. t
    end
    text[i] = s
  end
  vim.bo[buf].modifiable = true
  vim.api.nvim_buf_set_lines(buf, 0, -1, false, text)
  vim.bo[buf].modifiable = false
  vim.api.nvim_buf_clear_namespace(buf, ns, 0, -1)
  for _, m in ipairs(marks) do vim.api.nvim_buf_set_extmark(buf, ns, m[1], m[2], { end_col = m[3], hl_group = m[4] }) end
end

--- maps: list of {lhs, fn, description}; adds g? with an overview.
function M.keymaps(buf, maps)
  for _, m in ipairs(maps) do
    for _, lhs in ipairs(type(m[1]) == "table" and m[1] or { m[1] }) do
      vim.keymap.set("n", lhs, m[2], { buffer = buf, nowait = true, silent = true, desc = m[3] })
    end
  end
  vim.keymap.set("n", "g?", function()
    local lines = {}
    for _, m in ipairs(maps) do lines[#lines + 1] = ("%-12s %s"):format(type(m[1]) == "table" and table.concat(m[1], " ") or m[1], m[3]) end
    vim.lsp.util.open_floating_preview(lines, "text", { border = "rounded", title = " Keys " })
  end, { buffer = buf, desc = "Help" })
end

local function ok(w) return vim.api.nvim_win_get_config(w).relative == "" and vim.bo[vim.api.nvim_win_get_buf(w)].buftype == "" end

--- A window suitable for source code: not one of ours, a terminal or a sidebar.
function M.code_window()
  local prev = vim.fn.win_getid(vim.fn.winnr("#"))
  if prev ~= 0 and ok(prev) then return prev end
  for _, w in ipairs(vim.api.nvim_tabpage_list_wins(0)) do
    if ok(w) then return w end
  end
end

function M.open(path, line, col)
  if not ok(0) then
    local w = M.code_window()
    if w then vim.api.nvim_set_current_win(w) else vim.cmd("aboveleft split") end
  end
  vim.cmd("normal! m'")
  -- :edit would read the file again, and refuses to with unsaved changes.
  if vim.fs.normalize(vim.api.nvim_buf_get_name(0)) ~= vim.fs.normalize(path) then vim.cmd.edit(vim.fn.fnameescape(path)) end
  if line then
    pcall(vim.api.nvim_win_set_cursor, 0, { line, col or 0 })
    vim.cmd("normal! zz")
  end
end

--- Jumps to the source of a stack trace line like "at a.b.C$1.m(C.java:12)".
function M.follow(text)
  local server = require("cafebabe.server")
  local full, _, line = text:match("([%w_$.]+)%(([%w_$]+%.%a+):(%d+)%)")
  if full then
    local cls = full:gsub("^.*/", ""):gsub("%.[^.]*$", "")
    server.request("cafebabe/locate", { class = cls }, function(r)
      if r then M.open(r.path, tonumber(line)) else M.notify("No source for " .. cls, vim.log.levels.WARN) end
    end)
    return true
  end
  local path, l, c = text:match("(/[^:%[%]]+%.%a+):%[?(%d+)[,:]?(%d*)")
  if path then
    M.open(path, tonumber(l), math.max(0, (tonumber(c) or 1) - 1))
    return true
  end
  return false
end

--- Runs a command in a reusable terminal below the code. opts: {cwd, env, title, on_exit, height, window}
--- window() may name the window to use. Returns the job and its buffer.
local terms = {} ---@type table<string, {buf: integer, job: integer}>
function M.terminal(name, cmd, opts)
  local old = terms[name]
  local win
  if old then
    vim.fn.jobstop(old.job)
    if vim.api.nvim_buf_is_valid(old.buf) then win = vim.fn.win_findbuf(old.buf)[1] end
  end
  local back = vim.api.nvim_get_current_win()
  if opts.window then
    local w = opts.window()
    if win and win ~= w and vim.api.nvim_win_is_valid(win) then vim.api.nvim_win_close(win, true) end
    vim.api.nvim_set_current_win(w)
  elseif win then
    vim.api.nvim_set_current_win(win)
  else
    vim.cmd("botright " .. (opts.height or config.run.height) .. "split")
  end
  local buf = vim.api.nvim_create_buf(false, true)
  vim.api.nvim_win_set_buf(0, buf)
  M.window_options(0)
  local out = {}
  local job = vim.fn.jobstart(cmd, {
    term = true, cwd = opts.cwd, env = opts.env,
    on_stdout = opts.on_exit and function(_, d) vim.list_extend(out, d) end or nil,
    on_exit = function(_, code)
      if terms[name] and terms[name].buf == buf then terms[name].done = true end
      if opts.on_exit then opts.on_exit(code, out) end
    end,
  })
  terms[name] = { buf = buf, job = job }
  if old and vim.api.nvim_buf_is_valid(old.buf) then vim.api.nvim_buf_delete(old.buf, { force = true }) end
  pcall(vim.api.nvim_buf_set_name, buf, "cafebabe://" .. (opts.title or name))
  vim.keymap.set("n", "<cr>", function() M.follow(vim.api.nvim_get_current_line()) end, { buffer = buf, desc = "Go to source" })
  vim.keymap.set("n", "q", "<cmd>close<cr>", { buffer = buf, desc = "Close" })
  vim.cmd("normal! G")
  if vim.api.nvim_win_is_valid(back) then vim.api.nvim_set_current_win(back) end
  return job, buf
end

function M.stop_terminal(name)
  local t = terms[name]
  if not t or t.done then return false end
  vim.fn.jobstop(t.job)
  return true
end

return M
