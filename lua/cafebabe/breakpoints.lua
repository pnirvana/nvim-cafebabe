--- Breakpoints on top of nvim-dap's: switching off, editing in a form, listing.
local ui = require("cafebabe.ui")

local M = {}

local ns = vim.api.nvim_create_namespace("cafebabe.breakpoints")
local off = {} ---@type table<integer, table<integer, table>> buffer -> extmark -> what the breakpoint had

---@class cafebabe.Breakpoint
---@field buf integer
---@field line integer
---@field condition string?
---@field hitCondition string?
---@field logMessage string?
---@field enabled boolean

local function store() return require("dap.breakpoints") end

local function changed(buf)
  local set = store().get(buf)[buf] or {}
  for _, s in pairs(require("dap").sessions()) do s:set_breakpoints({ [buf] = set }) end
  require("cafebabe.debugger").render()
  -- LazyVim's status column remembers signs for a moment and is not drawn again by itself after that. Loading
  -- nvim-dap for the first breakpoint takes long enough for the new sign to be missed.
  vim.defer_fn(function() if vim.api.nvim_buf_is_valid(buf) then vim.api.nvim__redraw({ buf = buf, valid = false }) end end, 120)
end

--- All breakpoints, also those switched off, in file order.
---@return cafebabe.Breakpoint[]
function M.list()
  local out = {}
  for buf, list in pairs(store().get()) do
    for _, b in ipairs(list) do out[#out + 1] = { buf = buf, line = b.line, condition = b.condition, hitCondition = b.hitCondition, logMessage = b.logMessage, enabled = true } end
  end
  for buf, marks in pairs(off) do
    for id, b in pairs(marks) do
      local at = vim.api.nvim_buf_is_valid(buf) and vim.api.nvim_buf_get_extmark_by_id(buf, ns, id, {})
      if at and at[1] then out[#out + 1] = vim.tbl_extend("force", b, { buf = buf, line = at[1] + 1, enabled = false }) else marks[id] = nil end
    end
  end
  table.sort(out, function(a, b)
    if a.buf ~= b.buf then return vim.api.nvim_buf_get_name(a.buf) < vim.api.nvim_buf_get_name(b.buf) end
    return a.line < b.line
  end)
  return out
end

function M.at(buf, line)
  for _, b in ipairs(M.list()) do if b.buf == buf and b.line == line then return b end end
end

local function clear(b)
  store().remove(b.buf, b.line)
  for _, m in ipairs(vim.api.nvim_buf_get_extmarks(b.buf, ns, { b.line - 1, 0 }, { b.line - 1, -1 }, {})) do
    vim.api.nvim_buf_del_extmark(b.buf, ns, m[1])
    if off[b.buf] then off[b.buf][m[1]] = nil end
  end
end

function M.remove(b)
  clear(b)
  changed(b.buf)
end

--- Creates or replaces the breakpoint of a line.
---@param b cafebabe.Breakpoint
function M.set(b)
  clear(b)
  local function text(s) return s and vim.trim(s) ~= "" and vim.trim(s) or nil end
  if b.enabled then
    store().set({ condition = text(b.condition), hit_condition = text(b.hitCondition), log_message = text(b.logMessage) }, b.buf, b.line)
  else
    local id = vim.api.nvim_buf_set_extmark(b.buf, ns, b.line - 1, 0, { sign_text = "○", sign_hl_group = "CafebabeMuted", priority = 21 })
    off[b.buf] = off[b.buf] or {}
    off[b.buf][id] = { condition = text(b.condition), hitCondition = text(b.hitCondition), logMessage = text(b.logMessage) }
  end
  changed(b.buf)
end

function M.toggle()
  local buf, line = vim.api.nvim_get_current_buf(), vim.api.nvim_win_get_cursor(0)[1]
  local b = M.at(buf, line)
  if b then M.remove(b) else M.set({ buf = buf, line = line, enabled = true }) end
end

--- "Cart:21"
function M.place(b) return ("%s:%d"):format(vim.fn.fnamemodify(vim.api.nvim_buf_get_name(b.buf), ":t:r"), b.line) end

local LABELS = { "Condition    ", "Hit count    ", "Log message  ", "Enabled      " }
local HINTS = { "stop only if this is true", "5: from the 5th hit on, %5: every 5th, >5: after 5", "print this and go on; {expression} is evaluated", "" }

--- Form for the breakpoint of a line; creates one where there is none.
---@param b? cafebabe.Breakpoint
function M.edit(b)
  if not b then
    if vim.bo.buftype ~= "" then return ui.notify("Breakpoints belong into source code", vim.log.levels.WARN) end
    local buf, line = vim.api.nvim_get_current_buf(), vim.api.nvim_win_get_cursor(0)[1]
    b = M.at(buf, line) or { buf = buf, line = line, enabled = true }
  end
  local form = vim.api.nvim_create_buf(false, true)
  vim.bo[form].bufhidden = "wipe"
  vim.bo[form].filetype = "cafebabe-breakpoint"
  vim.b[form].completion = false
  local function field(s) return (s or ""):gsub("\n", " ") end
  vim.api.nvim_buf_set_lines(form, 0, -1, false, { (field(b.condition)), (field(b.hitCondition)), (field(b.logMessage)), b.enabled and "yes" or "no" })
  local marks = vim.api.nvim_create_namespace("cafebabe.breakpoint.form")
  local function labels()
    vim.api.nvim_buf_clear_namespace(form, marks, 0, -1)
    for i, l in ipairs(LABELS) do
      local text = vim.api.nvim_buf_get_lines(form, i - 1, i, false)[1]
      if text then
        vim.api.nvim_buf_set_extmark(form, marks, i - 1, 0, { virt_text = { { l, "CafebabeTitle" } }, virt_text_pos = "inline", right_gravity = false })
        if text == "" then vim.api.nvim_buf_set_extmark(form, marks, i - 1, 0, { virt_text = { { HINTS[i], "CafebabeMuted" } }, virt_text_pos = "inline" }) end
      end
    end
  end
  labels()
  vim.api.nvim_create_autocmd({ "TextChanged", "TextChangedI" }, { buffer = form, callback = labels })
  local win = vim.api.nvim_open_win(form, true, {
    relative = "cursor", row = 1, col = 0, width = math.min(76, vim.o.columns - 4), height = #LABELS, style = "minimal", border = "rounded",
    title = " Breakpoint " .. M.place(b) .. " ", footer = " <Enter> save  <Tab> next field  <Esc> cancel ",
  })
  vim.wo[win].wrap = false
  local function close()
    vim.cmd("stopinsert")
    if vim.api.nvim_win_is_valid(win) then vim.api.nvim_win_close(win, true) end
  end
  local function save()
    local l = vim.api.nvim_buf_get_lines(form, 0, -1, false)
    close()
    M.set({ buf = b.buf, line = b.line, condition = l[1], hitCondition = l[2], logMessage = l[3], enabled = not (l[4] or "yes"):lower():match("^%s*n") })
  end
  local function next_field()
    local at = vim.api.nvim_win_get_cursor(win)[1] % #LABELS + 1
    vim.api.nvim_win_set_cursor(win, { at, #(vim.api.nvim_buf_get_lines(form, at - 1, at, false)[1] or "") })
  end
  vim.keymap.set({ "n", "i" }, "<cr>", save, { buffer = form })
  vim.keymap.set({ "n", "i" }, "<tab>", next_field, { buffer = form })
  vim.keymap.set("n", "<esc>", close, { buffer = form, nowait = true })
  vim.keymap.set("n", "q", close, { buffer = form, nowait = true })
  vim.keymap.set("n", "<space>", function()
    if vim.api.nvim_win_get_cursor(win)[1] ~= 4 then return end
    local on = vim.api.nvim_get_current_line():match("^%s*y")
    vim.api.nvim_set_current_line(on and "no" or "yes")
  end, { buffer = form, nowait = true })
  vim.api.nvim_create_autocmd("WinLeave", { buffer = form, once = true, callback = function() vim.schedule(close) end })
end

return M
