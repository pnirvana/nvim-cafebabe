--- Debugger window: frames, variables, watches, console and breakpoints in one panel, values in the code and
--- single-key commands while the program is paused. nvim-dap does the talking; this listens to it.
local config = require("cafebabe.config")
local ui = require("cafebabe.ui")

local M = {}

local ns = vim.api.nvim_create_namespace("cafebabe.debugger")
local inline = vim.api.nvim_create_namespace("cafebabe.debugger.values")
local ID = "cafebabe"
local TABS = { "debugger", "console", "breakpoints" }

local watches = {} ---@type string[]
local exceptions = { uncaught = true, caught = false }

---@class cafebabe.DebugNode
---@field name string
---@field value string
---@field type string?
---@field ref integer what to ask for its children, 0 without any
---@field owner integer? reference it is an element of
---@field expr string? expression that leads to it
---@field path string identity across stops
---@field children cafebabe.DebugNode[]?
---@field watch integer?
---@field failed boolean?

local state = {
  tab = "breakpoints", open = {}, values = {}, before = {}, stop = 0,
}
local buf = {} ---@type table<string, integer>
local win = {} ---@type {left: integer?, right: integer?}
local render_vars, render_frames, refresh

local function valid(w) return w and vim.api.nvim_win_is_valid(w) end
local function loaded(b) return b and vim.api.nvim_buf_is_valid(b) end
local function ours(s) return s and s.config.type == "cafebabe" end
local function dap() return require("dap") end

-- ---------------------------------------------------------------- panel

local function escape(s) return (s:gsub("%%", "%%%%"):gsub("%s+", " ")) end

local function file_of(f)
  if f.source and f.source.name then return (f.source.name:gsub("%.%w+$", "")) end
  return ((f.class or "?"):gsub("^.*%.", ""))
end

local function title()
  local s = state
  if s.paused then
    local f = s.session.current_frame
    local at = f and ("%s:%d"):format(file_of(f), f.line) or ""
    if s.exception then return "%#CafebabeFailed#⏸ " .. escape(s.exception:gsub("^.*%.", "")) .. "  %#CafebabeMuted#" .. escape(at) end
    if s.spock then
      local row = ""
      if s.spock.row then
        local vals = vim.tbl_map(function(v) return v.name .. ": " .. v.value end, s.spock.values or {})
        row = (" › row %d%s"):format(s.spock.row, #vals > 0 and " [" .. table.concat(vals, ", ") .. "]" or "")
      end
      return "%#CafebabeRunning#⏸ " .. escape(s.spock.spec .. " › " .. s.spock.feature .. row) .. "  %#CafebabeMuted#" .. escape(at)
    end
    return "%#CafebabeRunning#⏸ " .. escape(at)
  end
  if s.session then return "%#CafebabePassed#● %#CafebabeMuted#" .. escape(s.title or "") .. " is running" end
  if s.title then return "%#CafebabeMuted#■ " .. escape(s.title) .. (s.launching and " is starting" or " has ended") end
  return ""
end

_G.CafebabeDebugTab = function(n) M.show(TABS[n], true) end

local function winbars()
  if not valid(win.left) then return end
  local names = { debugger = "Debugger", console = "Console", breakpoints = "Breakpoints" }
  local tabs = ""
  for i, t in ipairs(TABS) do
    local label = names[t] .. (t == "console" and state.unread and " •" or "")
    tabs = tabs .. ("%%%d@v:lua.CafebabeDebugTab@%%#%s# %s %%X"):format(i, t == state.tab and "TabLineSel" or "TabLine", label)
  end
  local right = valid(win.right)
  vim.wo[win.left].winbar = tabs .. "%#WinBar#" .. (right and "" or "%=" .. title() .. " ")
  if right then vim.wo[win.right].winbar = (state.tab == "console" and "%#CafebabeMuted# Log points" or "") .. "%#WinBar#%=%<" .. title() .. " " end
end

local function options(w)
  ui.window_options(w)
  vim.wo[w][0].winfixbuf = false
end

local function scroll(w, b)
  if valid(w) and vim.api.nvim_get_current_win() ~= w then vim.api.nvim_win_set_cursor(w, { vim.api.nvim_buf_line_count(b), 0 }) end
end

--- Puts the buffers of the current tab into the panel's windows.
local function layout()
  if not valid(win.left) then return end
  local left, right, share = nil, nil, 0.6
  if state.tab == "debugger" then left, right = buf.frames, buf.vars
  elseif state.tab == "breakpoints" then left = buf.breakpoints
  else
    left = loaded(state.terminal) and state.terminal or buf.console
    if left ~= buf.console and state.printed then right, share = buf.console, 0.35 end
  end
  if vim.api.nvim_win_get_buf(win.left) ~= left then vim.api.nvim_win_set_buf(win.left, left) options(win.left) end
  if right then
    local width = math.floor((vim.api.nvim_win_get_width(win.left) + (valid(win.right) and vim.api.nvim_win_get_width(win.right) or 0)) * share)
    if not valid(win.right) then
      win.right = vim.api.nvim_open_win(right, false, { split = "right", win = win.left, width = width })
      options(win.right)
    elseif vim.api.nvim_win_get_buf(win.right) ~= right then
      vim.api.nvim_win_set_buf(win.right, right)
      options(win.right)
    end
    vim.api.nvim_win_set_width(win.right, width)
  elseif valid(win.right) then
    vim.api.nvim_win_close(win.right, true)
    win.right = nil
  end
  if state.tab == "console" then
    state.unread = false
    scroll(win.left, left)
    if right then scroll(win.right, right) end
  end
  winbars()
end

local function is_open() return valid(win.left) and vim.api.nvim_win_get_tabpage(win.left) == vim.api.nvim_get_current_tabpage() end

function M.close()
  for _, k in ipairs({ "right", "left" }) do
    if valid(win[k]) then pcall(vim.api.nvim_win_close, win[k], true) end
    win[k] = nil
  end
end

local maps
local function open()
  if is_open() then return end
  M.close()
  if not loaded(buf.frames) then
    for _, n in ipairs({ "frames", "vars", "console", "breakpoints" }) do buf[n] = ui.scratch("cafebabe-debug-" .. n) end
    maps()
  end
  win.left = vim.api.nvim_open_win(buf.breakpoints, false, { split = "below", win = -1, height = config.debug.height })
  options(win.left)
  layout()
end

---@param tab "debugger"|"console"|"breakpoints"
function M.show(tab, focus)
  state.tab = tab
  state.hidden = false
  open()
  layout()
  M.render()
  if focus then vim.api.nvim_set_current_win(win.left) end
end

function M.toggle()
  if is_open() then
    state.hidden = true
    return M.close()
  end
  M.show(state.paused and "debugger" or (state.session or loaded(state.terminal)) and "console" or "breakpoints", true)
end

local function next_tab()
  for i, t in ipairs(TABS) do if t == state.tab then return M.show(TABS[i % #TABS + 1], true) end end
end

local function tab_keys(b)
  for i, t in ipairs(TABS) do vim.keymap.set("n", tostring(i), function() M.show(t, true) end, { buffer = b, nowait = true, desc = "Show " .. t }) end
  vim.keymap.set("n", "q", M.toggle, { buffer = b, nowait = true, desc = "Close" })
end

-- ---------------------------------------------------------------- console

--- Adds program output or a log point's message; a main class writes to its own terminal instead.
function M.print(text, kind)
  if not loaded(buf.console) then open() if state.hidden or not state.session and not state.launching then M.close() end end
  local b = buf.console
  local last = vim.api.nvim_buf_line_count(b) - 1
  local tail = vim.api.nvim_buf_get_lines(b, last, last + 1, false)[1]
  local lines = vim.split(text:gsub("\r", ""):gsub("\27%[[%d;]*m", ""), "\n")
  if kind == "log" and tail ~= "" then table.insert(lines, 1, "") end
  vim.bo[b].modifiable = true
  vim.api.nvim_buf_set_text(b, last, #tail, last, #tail, lines)
  vim.bo[b].modifiable = false
  if kind then
    vim.api.nvim_buf_set_extmark(b, ns, last, #tail, { end_row = vim.api.nvim_buf_line_count(b) - 1, end_col = 0, strict = false, hl_group = kind == "err" and "CafebabeFailed" or "CafebabeRunning" })
  end
  local first = kind == "log" and not state.printed
  state.printed = state.printed or kind == "log"
  if is_open() and state.tab == "console" then
    if first then layout() end
    local w = vim.api.nvim_win_get_buf(win.left) == b and win.left or win.right
    if valid(w) then scroll(w, b) end
  elseif not state.unread then
    state.unread = true
    winbars()
  end
end

--- Window for the terminal of a debugged main class.
function M.console_window()
  state.hidden = false
  state.tab = "console"
  open()
  layout()
  return win.left
end

function M.use_terminal(b)
  state.terminal = b
  tab_keys(b)
  local hint = vim.api.nvim_buf_set_extmark(b, ns, 0, 0, { virt_text = { { "No output yet", "CafebabeMuted" } }, virt_text_pos = "overlay" })
  vim.api.nvim_buf_attach(b, false, { on_lines = function()
    if state.terminal ~= b then return true end
    if hint and vim.api.nvim_buf_get_lines(b, 0, 1, false)[1] ~= "" then
      hint = nil
      vim.schedule(function() if loaded(b) then vim.api.nvim_buf_clear_namespace(b, ns, 0, -1) end end)
    end
    if not state.unread and not (is_open() and state.tab == "console") then
      state.unread = true
      vim.schedule(winbars)
    end
  end })
  winbars()
end

-- ---------------------------------------------------------------- value trees

local function node(v, parent, owner)
  local expr = v.evaluateName
  if parent then
    if not parent.expr then expr = nil
    elseif v.name:match("^%[%d+%]$") then expr = parent.expr .. v.name
    elseif v.name:match("^[%w_$]+$") then expr = parent.expr .. "." .. v.name
    elseif v.name:match('^".*"$') then expr = parent.expr .. "[" .. v.name .. "]"
    else expr = nil end
  end
  local n = { name = v.name, value = v.value, type = v.type, ref = v.variablesReference or 0, owner = owner, expr = expr, path = (parent and parent.path or state.prefix or "") .. "/" .. v.name }
  state.values[n.path] = n.value
  return n
end

local function children(n, done)
  if n.children or n.loading or not state.session then return end
  n.loading = true
  local stop = state.stop
  state.session:request("variables", { variablesReference = n.ref }, function(err, r)
    n.loading = false
    if stop ~= state.stop then return end
    n.children = {}
    if err then n.children[1] = { name = "error", value = tostring(err.message or err), ref = 0, path = n.path .. "/error", failed = true } end
    for _, v in ipairs(r and r.variables or {}) do n.children[#n.children + 1] = node(v, n, n.ref) end
    done()
  end)
end

local function value_hl(n)
  if n.failed then return "CafebabeFailed" end
  local before = state.before[n.path]
  if before and before ~= n.value then return "CafebabeChanged" end
  if n.value:match('^["\']') then return "String" end
  if n.value:match("^%-?%d") then return "Number" end
  if n.value == "null" then return "CafebabeMuted" end
  if n.value == "true" or n.value == "false" then return "Boolean" end
end

--- Lines for `list` and what is unfolded below; loads what is missing and calls `again` when it is there.
local function tree(list, depth, lines, rows, again)
  for _, n in ipairs(list) do
    local open_ = state.open[n.path:gsub("^[^/]*", "")]
    local kids = n.ref > 0 or n.group
    rows[#lines + 1] = n
    lines[#lines + 1] = {
      { ("  "):rep(depth) .. (kids and (open_ and "▾ " or "▸ ") or "  "), "CafebabeMuted" },
      { n.name, n.group and "CafebabeTitle" or "Identifier" },
      { n.group and "" or " = ", "CafebabeMuted" },
      { n.value, value_hl(n) },
    }
    if kids and open_ then
      if n.children then tree(n.children, depth + 1, lines, rows, again) else children(n, again) end
    end
  end
end

local function fold(n)
  if not n or n.ref == 0 and not n.group then return false end
  local k = n.path:gsub("^[^/]*", "")
  state.open[k] = not state.open[k]
  return true
end

local function whole(n)
  local text = n.value:gsub("\\n", "\n")
  if n.type and n.type ~= "" and n.type ~= "null" then text = n.type .. "\n\n" .. text end
  vim.lsp.util.open_floating_preview(vim.split(text, "\n"), "text", { border = "rounded", title = " " .. n.name .. " ", max_width = math.floor(vim.o.columns * 0.8), max_height = math.floor(vim.o.lines * 0.6) })
end

--- Where an expression belongs to: the selected frame, or the cursor in the code while nothing is paused.
local function place()
  local f = state.paused and state.session.current_frame
  if not f then
    local w = ui.code_window()
    return w and { path = vim.api.nvim_buf_get_name(vim.api.nvim_win_get_buf(w)), line = vim.api.nvim_win_get_cursor(w)[1] }
  end
  local names = {}
  for _, v in ipairs(state.roots or {}) do if v.name:match("^[%a_$][%w_$]*$") then names[#names + 1] = { name = v.name, type = v.type and v.type:match("[^.]+$") } end end
  return f.source and { path = f.source.path, line = f.line, names = names }
end

local function set_value(n)
  if not n or n.group or n.failed then return end
  if not state.paused then return ui.notify("The program is running", vim.log.levels.WARN) end
  require("cafebabe.expression").ask({ title = n.name .. " =", default = not n.value:match("^[%w$_.]+@%d+$") and n.value or "", place = place() }, function(text)
    if not state.paused then return end
    local frame = state.session.current_frame.id
    local function done(err)
      if err then return ui.notify(tostring(err.message or err), vim.log.levels.ERROR) end
      refresh()
    end
    if n.owner then state.session:request("setVariable", { variablesReference = n.owner, name = n.name, value = text, frameId = frame }, done)
    else state.session:request("evaluate", { expression = n.expr .. " = (" .. text .. ")", frameId = frame, context = "repl" }, done) end
  end)
end

-- ---------------------------------------------------------------- frames and variables

local function under(w, rows) return valid(w) and rows and rows[vim.api.nvim_win_get_cursor(w)[1]] or nil end

local function is_library(f) return f.presentationHint == "subtle" end

function render_frames()
  if not loaded(buf.frames) then return end
  local lines, rows = {}, {}
  local current = state.paused and state.session.current_frame
  if not state.paused then
    lines[1] = { { state.session and "The program is running." or "Nothing is being debugged.", "CafebabeMuted" } }
  else
    local i, at = 1, 1
    while state.frames[i] do
      local f = state.frames[i]
      local j = i
      while is_library(f) and state.frames[j + 1] and is_library(state.frames[j + 1]) do j = j + 1 end
      local has_current = false
      for k = i, j do has_current = has_current or current and state.frames[k].id == current.id end
      if j > i and not state.library and not has_current then
        rows[#lines + 1] = { library = true }
        lines[#lines + 1] = { { ("  … %d library frames"):format(j - i + 1), "CafebabeMuted" } }
      else
        for k = i, j do
          f = state.frames[k]
          local me = current and f.id == current.id
          if me then at = #lines + 1 end
          rows[#lines + 1] = { frame = f }
          lines[#lines + 1] = {
            { me and "▸ " or "  ", "CafebabeRunning" }, { f.name, is_library(f) and "CafebabeMuted" or me and "CafebabeTitle" or nil },
            { ("  %s:%d"):format(file_of(f), f.line), "CafebabeMuted" },
          }
        end
      end
      i = j + 1
    end
    if state.threads > 1 then lines[#lines + 1] = { { ("  Thread %s, t shows another"):format(state.thread or "?"), "CafebabeMuted" } } end
    state.frame_row = at
  end
  state.frame_rows = rows
  ui.render(buf.frames, ns, lines)
end

function render_vars()
  if not loaded(buf.vars) then return end
  local lines, rows = {}, {}
  if state.paused then
    local list = vim.list_extend({}, state.roots or {})
    if #watches > 0 then list[#list + 1] = { name = "Watches", value = "", group = true, ref = 0, path = "/Watches", children = state.watched or {} } end
    tree(list, 0, lines, rows, render_vars)
    if #lines == 0 then lines[1] = { { state.roots and "No variables here" or "…", "CafebabeMuted" } } end
  end
  state.var_rows = rows
  ui.render(buf.vars, ns, lines)
end

local function render_breakpoints()
  if not loaded(buf.breakpoints) then return end
  local lines, rows = {}, {}
  for _, b in ipairs(require("cafebabe.breakpoints").list()) do
    rows[#lines + 1] = { breakpoint = b }
    local extra = {}
    if b.condition then extra[#extra + 1] = "if " .. b.condition end
    if b.hitCondition then extra[#extra + 1] = "hits " .. b.hitCondition end
    if b.logMessage then extra[#extra + 1] = "log " .. b.logMessage end
    local code = vim.api.nvim_buf_is_loaded(b.buf) and vim.trim(vim.api.nvim_buf_get_lines(b.buf, b.line - 1, b.line, false)[1] or "") or ""
    lines[#lines + 1] = {
      { b.enabled and "[x] " or "[ ] ", b.enabled and "CafebabeRunning" or "CafebabeMuted" }, { require("cafebabe.breakpoints").place(b) },
      { #extra > 0 and "  " .. table.concat(extra, ", ") or "", "CafebabeChanged" }, { "  " .. code, "CafebabeMuted" },
    }
  end
  if #lines == 0 then lines[1] = { { "    No breakpoints in the code", "CafebabeMuted" } } end
  for _, x in ipairs({ { "uncaught", "Uncaught exceptions" }, { "caught", "Caught exceptions" } }) do
    rows[#lines + 1] = { exception = x[1] }
    lines[#lines + 1] = { { exceptions[x[1]] and "[x] " or "[ ] ", exceptions[x[1]] and "CafebabeRunning" or "CafebabeMuted" }, { x[2] } }
  end
  state.breakpoint_rows = rows
  ui.render(buf.breakpoints, ns, lines)
end

function M.render()
  render_frames()
  render_vars()
  render_breakpoints()
  winbars()
end

local function evaluate_watches()
  state.watched = {}
  local stop, frame = state.stop, state.session.current_frame
  for i, w in ipairs(watches) do
    state.watched[i] = { name = w, value = "…", ref = 0, expr = w, watch = i, path = (state.prefix or "") .. "/Watches/" .. w }
    state.session:request("evaluate", { expression = w, frameId = frame and frame.id, context = "watch" }, function(err, r)
      if stop ~= state.stop or not state.watched[i] or watches[i] ~= w then return end
      local n = node({ name = w, value = err and tostring(err.message or err) or r.result, type = r and r.type, variablesReference = r and r.variablesReference }, nil)
      n.path = (state.prefix or "") .. "/Watches/" .. w
      n.expr, n.watch, n.failed = w, i, err ~= nil
      state.values[n.path] = n.value
      state.watched[i] = n
      render_vars()
    end)
  end
end

--- Shows variables at the end of the lines that declare them and on the current line.
local function values_in_code()
  if state.inlined and loaded(state.inlined) then vim.api.nvim_buf_clear_namespace(state.inlined, inline, 0, -1) end
  local f = state.paused and state.session.current_frame
  if not config.debug.inline_values or not f or not f.source or not f.source.path or not state.roots then return end
  local b = vim.fn.bufnr(f.source.path)
  if b < 0 or not vim.api.nvim_buf_is_loaded(b) then return end
  state.inlined = b
  local first = math.max(1, math.min(f.start and f.start > 0 and f.start or f.line, f.line))
  local method = f.name:gsub("^.*%.", "")
  for l = first, math.max(1, first - 6), -1 do -- parameters stand above the first instruction
    local text = vim.api.nvim_buf_get_lines(b, l - 1, l, false)[1] or ""
    if text:find(method, 1, true) and text:find("(", 1, true) then first = l break end
  end
  local code = vim.api.nvim_buf_get_lines(b, first - 1, f.line, false)
  local at = {}
  for _, v in ipairs(state.roots) do
    if v.name:match("^[%w_$]+$") and v.name ~= "this" and v.name ~= "exception" then
      local declared
      for i, text in ipairs(code) do
        local plain = text:gsub("//.*", ""):gsub('"[^"]*"', function(s) return s:find("%$") and s or ('"%s"'):format((" "):rep(#s - 2)) end)
        if (not declared or i == #code) and plain:find("%f[%w_$]" .. vim.pesc(v.name) .. "%f[^%w_$]") then
          declared = declared or i
          at[i] = at[i] or {}
          table.insert(at[i], v)
        end
      end
    end
  end
  for i, list in pairs(at) do
    local chunks = { { "   " } }
    for k, v in ipairs(list) do
      local text = v.value:gsub("%s+", " ")
      if vim.fn.strchars(text) > 60 then text = vim.fn.strcharpart(text, 0, 59) .. "…" end
      local hl = value_hl(v) == "CafebabeChanged" and "CafebabeChanged" or "CafebabeInline"
      chunks[#chunks + 1] = { (k > 1 and ", " or "") .. v.name .. " = " .. text, hl }
    end
    pcall(vim.api.nvim_buf_set_extmark, b, inline, first + i - 2, 0, { virt_text = chunks, virt_text_pos = "eol", hl_mode = "combine", priority = 250 })
  end
end

--- Asks for the variables of the current frame again.
function refresh()
  if not state.paused or not state.scope then return end
  state.before = vim.deepcopy(state.values) -- marks what the edit changed
  state.session:request("variables", { variablesReference = state.scope }, function() end)
end

local function select_frame(f)
  if not f or not state.paused or state.session.current_frame and f.id == state.session.current_frame.id then return end
  state.roots, state.scope = nil, nil
  state.session:_frame_set(f)
  render_frames()
  render_vars()
  winbars()
end

--- Where nvim-dap shows a frame: in a code window, never in ours. Keeps the focus while walking through frames.
local function show_location(b, line, col)
  local back = vim.api.nvim_get_current_win()
  local target
  for _, w in ipairs(vim.api.nvim_tabpage_list_wins(0)) do
    if vim.api.nvim_win_get_buf(w) == b and vim.api.nvim_win_get_config(w).relative == "" and (not target or w == back) then target = w end
  end
  if not target and vim.bo[vim.api.nvim_win_get_buf(back)].buftype == "" and vim.api.nvim_win_get_config(back).relative == "" then target = back end
  target = target or ui.code_window()
  if not target then target = vim.api.nvim_open_win(b, false, { split = "above", win = -1 }) end
  if vim.api.nvim_win_get_buf(target) ~= b then vim.api.nvim_win_set_buf(target, b) end
  line = math.max(1, math.min(line, vim.api.nvim_buf_line_count(b)))
  vim.api.nvim_win_call(target, function()
    local seen = line > vim.fn.line("w0") and line < vim.fn.line("w$")
    vim.api.nvim_win_set_cursor(target, { line, 0 })
    vim.cmd("normal! ^" .. (seen and "" or "zz"))
    pcall(vim.cmd, "normal! zv")
  end)
  local walking = back == win.left and state.tab == "debugger"
  if not (walking and state.walking) then
    if vim.api.nvim_get_mode().mode:sub(1, 1) == "t" then vim.cmd("stopinsert") end
    vim.api.nvim_set_current_win(target)
  end
end

local function pick_thread()
  if not state.paused then return end
  state.session:request("threads", nil, function(err, r)
    if err or not r then return end
    table.sort(r.threads, function(a, b) return a.name < b.name end)
    vim.ui.select(r.threads, { prompt = "Thread", format_item = function(t) return t.name end }, function(t)
      if not t or not state.paused then return end
      state.session:request("stackTrace", { threadId = t.id, startFrame = 0 }, function(e, s)
        if e or not s or #s.stackFrames == 0 then return ui.notify("This thread runs no code of the program", vim.log.levels.WARN) end
        state.session.stopped_thread_id = t.id
        state.session.threads[t.id] = state.session.threads[t.id] or { id = t.id, name = t.name, stopped = true }
        state.session.threads[t.id].frames = s.stackFrames
        state.frames, state.thread, state.spock = s.stackFrames, t.name, type(s.spock) == "table" and s.spock or nil
        local first = vim.iter(s.stackFrames):find(function(f) return not is_library(f) end) or s.stackFrames[1]
        state.session.current_frame = nil
        select_frame(first)
      end)
    end)
  end)
end

-- ---------------------------------------------------------------- evaluation

--- Evaluates an expression in the current frame and shows the result at the cursor.
function M.evaluate(expr)
  if not state.paused then return ui.notify("Expressions can be evaluated while the program is paused", vim.log.levels.WARN) end
  if not expr or expr == "" then
    return require("cafebabe.expression").ask({ title = "Evaluate", place = place() }, M.evaluate)
  end
  local f = state.session.current_frame
  state.session:request("evaluate", { expression = expr, frameId = f and f.id, context = "hover" }, function(err, r)
    if err then
      return vim.lsp.util.open_floating_preview(vim.split(tostring(err.message or err), "\n"), "text", { border = "rounded", title = " " .. expr:gsub("%s+", " ") .. " " })
    end
    local root = node({ name = expr:gsub("%s+", " "), value = r.result, type = r.type, variablesReference = r.variablesReference }, nil)
    root.expr, root.path = expr, (state.prefix or "") .. "/Evaluate/" .. expr
    if root.ref == 0 then return whole(root) end
    state.open["/Evaluate/" .. expr] = true
    local b = ui.scratch("cafebabe-debug-value")
    vim.bo[b].bufhidden = "wipe"
    local rows, w
    local function draw()
      if not loaded(b) then return end
      local lines = {}
      rows = {}
      tree({ root }, 0, lines, rows, draw)
      ui.render(b, ns, lines)
      local width = 30
      for _, l in ipairs(vim.api.nvim_buf_get_lines(b, 0, -1, false)) do width = math.max(width, vim.fn.strdisplaywidth(l) + 1) end
      width = math.min(width, math.floor(vim.o.columns * 0.7))
      local height = math.min(#lines, math.floor(vim.o.lines * 0.5))
      if not w then
        w = vim.api.nvim_open_win(b, true, { relative = "cursor", row = 1, col = 0, width = width, height = height, style = "minimal", border = "rounded", title = " Evaluate " })
        vim.wo[w].wrap, vim.wo[w].cursorline = false, true
        vim.api.nvim_create_autocmd("WinLeave", { buffer = b, once = true, callback = function() vim.schedule(function() if valid(w) then vim.api.nvim_win_close(w, true) end end) end })
      else
        vim.api.nvim_win_set_config(w, { width = width, height = height })
      end
    end
    draw()
    local function here() return under(w, rows) end
    ui.keymaps(b, {
      { { "<cr>", "<tab>", "za" }, function() if fold(here()) then draw() end end, "Unfold or fold" },
      { "e", function() local n = here() vim.api.nvim_win_close(w, true) set_value(n) end, "Change the value" },
      { "w", function() local n = here() if n and n.expr then M.watch(n.expr) end end, "Add to the watches" },
      { "K", function() local n = here() if n then whole(n) end end, "Whole value" },
      { { "q", "<esc>" }, "<cmd>close<cr>", "Close" },
    })
  end)
end

--- The expression under the cursor: `a.b.c` up to the word the cursor is on, with empty parentheses after it.
local function expression()
  local line, col = vim.api.nvim_get_current_line(), vim.api.nvim_win_get_cursor(0)[2] + 1
  if not line:sub(col, col):match("[%w_$]") then return nil end
  local last = col
  while line:sub(last + 1, last + 1):match("[%w_$]") do last = last + 1 end
  local first = col
  while first > 1 do
    local rest = line:sub(1, first - 1)
    if rest:match("[%w_$.]$") then first = first - 1
    elseif rest:match("%.%w+%(%)$") then first = first - 2
    else break end
  end
  return (line:sub(first, last):gsub("^%.+", "")) .. (line:match("^%(%)", last + 1) or "")
end

function M.evaluate_here()
  local mode = vim.fn.mode()
  if mode == "v" or mode == "V" then
    local text = table.concat(vim.fn.getregion(vim.fn.getpos("v"), vim.fn.getpos("."), { type = mode }), "\n")
    vim.api.nvim_feedkeys(vim.keycode("<esc>"), "nx", false)
    return M.evaluate(vim.trim(text))
  end
  M.evaluate(expression())
end

function M.watch(expr)
  if not expr or expr == "" then
    return require("cafebabe.expression").ask({ title = "Watch", place = place() }, M.watch)
  end
  if not vim.tbl_contains(watches, expr) then watches[#watches + 1] = expr end
  state.open["/Watches"] = true
  if state.paused then evaluate_watches() end
  render_vars()
end

local function edit_watch(n)
  local old = watches[n.watch]
  require("cafebabe.expression").ask({ title = "Watch", default = old, place = place() }, function(x)
    local at = vim.fn.index(watches, old) + 1
    if at == 0 or x == old then return end
    if vim.tbl_contains(watches, x) then table.remove(watches, at) else watches[at] = x end
    if state.paused then evaluate_watches() end
    render_vars()
  end)
end

-- ---------------------------------------------------------------- commands and keys

--- Steps; a key pressed before the last step has finished is kept until then.
local function go(what)
  return function()
    if not state.session then return ui.notify("Nothing is being debugged", vim.log.levels.WARN) end
    if not state.paused or state.stepping or not state.session.stopped_thread_id then
      if state.stepping then state.queued = what end
      return
    end
    state.stepping = true
    what()
  end
end

--- The calls that come after the one stepped into last, if that was on the same line of the same frame.
local function remaining(targets, f)
  local e, before, out = (state.entered or {})[#state.frames], {}, {}
  if not e or e.path ~= f.source.path or e.line ~= f.line then e = { index = 0 } end
  for i, t in ipairs(targets) do
    local key = t.name == "<init>" and t.name .. t.owner or t.name
    if i <= e.index then before[key] = (before[key] or 0) + 1
    else out[#out + 1] = vim.tbl_extend("force", t, { nth = t.nth - (before[key] or 0), index = i }) end
  end
  return out
end

--- What was stepped into is kept per depth of the stack.
local function forget(from)
  for d in pairs(state.entered or {}) do if d >= from then state.entered[d] = nil end end
end

--- Forgets what was stepped into when the step is not one that comes back to that line.
local function leaving(what, always)
  return function()
    forget(always and 0 or #state.frames)
    what()
  end
end

--- With several calls on the line, asks which one to step into.
local function step_into()
  local s, f, stop = state.session, state.frames[1], state.stop
  local function enter(target)
    forget(#state.frames)
    state.entered = state.entered or {}
    state.entered[#state.frames] = target and { path = f.source.path, line = f.line, index = target.index } or nil
    s:_step("stepIn", target and { target = target } or nil)
  end
  local path = f and f.source and f.source.path
  local b = path and vim.fn.bufnr(path) or -1
  local client = b > 0 and vim.lsp.get_clients({ name = "cafebabe", bufnr = b })[1]
  if not client then return enter() end
  client:request("cafebabe/stepTargets", { uri = vim.uri_from_fname(path), line = f.line - 1 }, function(err, targets)
    if stop ~= state.stop or not state.paused then return end
    if err or type(targets) ~= "table" then return enter() end
    targets = remaining(targets, f)
    if #targets == 0 then return enter() end
    if #targets == 1 then return enter(vim.tbl_extend("force", targets[1], { only = true })) end
    vim.ui.select(targets, { prompt = "Step into", kind = "cafebabe", format_item = function(t) return t.label end }, function(t)
      if stop ~= state.stop or not state.paused then return end
      if t then return enter(t) end
      state.stepping, state.queued = false, nil
    end)
  end, b)
end

local over, into, out, resume, cursor =
  go(leaving(function() dap().step_over() end)), go(step_into), go(leaving(function() dap().step_out() end)), go(leaving(function() dap().continue() end, true)), go(leaving(function() dap().run_to_cursor() end, true))

function M.stop()
  if not state.session then return end
  if state.kind == "attach" then dap().disconnect({ terminateDebuggee = false }) else dap().terminate() end
end

function M.pause()
  if state.session and not state.paused then state.session:request("pause", { threadId = 0 }, function() end) end
end

local letters = {
  { "n", over, "Step over" }, { "i", into, "Step into" }, { "o", out, "Step out" }, { "c", resume, "Continue" }, { "r", cursor, "Run to cursor" },
  { "K", M.evaluate_here, "Evaluate", { "n", "x" } },
  { "b", function() require("cafebabe.breakpoints").toggle() end, "Toggle breakpoint" }, { "B", function() require("cafebabe.breakpoints").edit() end, "Edit breakpoint" },
  { "q", function() M.stop() end, "Stop" }, { "I", function() M.letters(false) end, "Normal keys until the next stop" },
}
local functions = { { "<F7>", into, "Step into" }, { "<F8>", over, "Step over" }, { "<S-F8>", out, "Step out" }, { "<F20>", out, "Step out" }, { "<F9>", resume, "Continue" } }

local HELP = {}
for _, k in ipairs(letters) do HELP[#HELP + 1] = ("%-8s %s"):format(k[1], k[3]) end
vim.list_extend(HELP, { "", "F7 into, F8 over, Shift-F8 out, F9 continue" })
letters[#letters + 1] = { "g?", function() vim.lsp.util.open_floating_preview(HELP, "text", { border = "rounded", title = " Debug keys " }) end, "Help" }

local mapped = {} ---@type table<integer, table<string, table|false>> buffer -> mode and key -> what was mapped there

local function map(b, set)
  mapped[b] = mapped[b] or {}
  for _, k in ipairs(set) do
    for _, mode in ipairs(k[4] or { "n" }) do
      local id = mode .. k[1]
      local now = vim.api.nvim_buf_call(b, function() return vim.fn.maparg(k[1], mode, false, true) end)
      if now.desc ~= "Debug: " .. k[3] then
        mapped[b][id] = now.buffer == 1 and now or false
        vim.keymap.set(mode, k[1], k[2], { buffer = b, nowait = true, silent = true, desc = "Debug: " .. k[3] })
      end
    end
  end
end

local function unmap(b, set)
  if not mapped[b] then return end
  for _, k in ipairs(set) do
    for _, mode in ipairs(k[4] or { "n" }) do
      local old = mapped[b][mode .. k[1]]
      if old ~= nil and loaded(b) then
        pcall(vim.keymap.del, mode, k[1], { buffer = b })
        if old then vim.api.nvim_buf_call(b, function() vim.fn.mapset(mode, false, old) end) end
      end
      mapped[b][mode .. k[1]] = nil
    end
  end
  if vim.tbl_isempty(mapped[b]) then mapped[b] = nil end
end

local function map_current()
  local b = vim.api.nvim_get_current_buf()
  local ft = vim.bo[b].filetype
  if not state.keys or vim.bo[b].buftype ~= "" or ft ~= "java" and ft ~= "groovy" then return end
  map(b, functions)
  if state.letters and config.debug.keys then map(b, letters) end
end

--- Turns the single-letter keys on or off while paused.
function M.letters(on)
  if on == nil then on = not state.letters end
  state.letters = on
  if on then return map_current() end
  for b in pairs(vim.deepcopy(mapped)) do unmap(b, letters) end
  if state.paused then ui.notify("Normal keys. F7, F8 and F9 still step; :Cafebabe debug-keys brings the letters back") end
end

local function keys(on)
  state.keys = on
  if on then
    state.letters = true
    return map_current()
  end
  for b in pairs(vim.deepcopy(mapped)) do unmap(b, letters) unmap(b, functions) end
end

function maps()
  for _, n in ipairs({ "frames", "vars", "console", "breakpoints" }) do tab_keys(buf[n]) end
  local stepping = { { "n", over, "Step over" }, { "i", into, "Step into" }, { "o", out, "Step out" }, { "c", resume, "Continue" }, { "P", function() M.pause() end, "Pause" }, { "S", function() M.stop() end, "Stop" } }
  vim.list_extend(stepping, functions)
  local common = { { "g<tab>", next_tab, "Next tab (also 1, 2, 3)" } }
  vim.list_extend(common, stepping)
  local function with(list) return vim.list_extend(list, common) end
  local function var() return under(win.right, state.var_rows) end
  ui.keymaps(buf.frames, with({
    { "<cr>", function()
      local r = under(win.left, state.frame_rows)
      if not r then return end
      if r.library then state.library = true return render_frames() end
      select_frame(r.frame)
      local w = ui.code_window()
      if w then vim.api.nvim_set_current_win(w) end
    end, "Go to the code, unfold library frames" },
    { "t", pick_thread, "Other threads" },
    { "L", function() state.library = not state.library render_frames() end, "Show or fold library frames" },
    { "R", function()
      if not state.paused then return end
      state.session:request("restartFrame", { frameId = state.session.current_frame.id }, function(err) if err then ui.notify(tostring(err.message or err), vim.log.levels.ERROR) end end)
    end, "Run this frame again from its start" },
  }))
  ui.keymaps(buf.vars, with({
    { { "<cr>", "<tab>", "za" }, function() local n = var() if fold(n) then render_vars() elseif n then whole(n) end end, "Unfold or fold" },
    { "e", function() local n = var() if n and n.watch then edit_watch(n) else set_value(n) end end, "Change the value, or the expression of a watch" },
    { "w", function() local n = var() if n and n.expr then M.watch(n.expr) elseif n and not n.group then M.watch() end end, "Add to the watches" },
    { "a", function() M.watch() end, "Watch an expression" },
    { { "x", "dd" }, function()
      local n = var()
      if n and n.watch then table.remove(watches, n.watch) if state.paused then evaluate_watches() end render_vars() end
    end, "Remove the watch" },
    { "y", function() local n = var() if n then vim.fn.setreg("+", n.value) vim.fn.setreg('"', n.value) ui.notify("Copied the value") end end, "Copy the value" },
    { "K", function() local n = var() if n and not n.group then whole(n) end end, "Whole value" },
  }))
  local function bp() return under(win.left, state.breakpoint_rows) or {} end
  local B = require("cafebabe.breakpoints")
  ui.keymaps(buf.breakpoints, with({
    { "<cr>", function()
      local b = bp().breakpoint
      if b then ui.open(vim.api.nvim_buf_get_name(b.buf), b.line) end
    end, "Go to the code" },
    { { "<space>", "x" }, function()
      local r = bp()
      if r.breakpoint then r.breakpoint.enabled = not r.breakpoint.enabled B.set(r.breakpoint) end
      if r.exception then
        exceptions[r.exception] = not exceptions[r.exception]
        M.exceptions(state.session)
        render_breakpoints()
      end
    end, "Switch on or off" },
    { "e", function() if bp().breakpoint then B.edit(bp().breakpoint) end end, "Edit" },
    { "dd", function() if bp().breakpoint then B.remove(bp().breakpoint) end end, "Delete" },
  }))
  ui.keymaps(buf.console, with({ { "<cr>", function() ui.follow(vim.api.nvim_get_current_line()) end, "Go to source of stack frame" } }))
  vim.api.nvim_create_autocmd("CursorMoved", { buffer = buf.frames, callback = function()
    local r = under(win.left, state.frame_rows)
    if not r or not r.frame or vim.api.nvim_get_current_win() ~= win.left then return end
    state.walking = true
    select_frame(r.frame)
    vim.schedule(function() state.walking = false end)
  end })
end

function M.exceptions(session)
  local filters = {}
  for k, on in pairs(exceptions) do if on then filters[#filters + 1] = k end end
  dap().defaults.cafebabe.exception_breakpoints = filters
  if session then session:set_exception_breakpoints(filters) end
end

-- ---------------------------------------------------------------- session

--- Announces a session before it connects. kind: main, test or attach
function M.prepare(kind, name)
  if not config.debug.ui then return end
  state = {
    kind = kind, title = name, launching = true, tab = state.tab, open = state.open, values = {}, before = {}, stop = state.stop + 1, inlined = state.inlined,
    frames = {}, threads = 0, letters = true,
  }
  if loaded(buf.console) then
    vim.bo[buf.console].modifiable = true
    vim.api.nvim_buf_set_lines(buf.console, 0, -1, false, {})
    vim.bo[buf.console].modifiable = false
  end
  if kind == "attach" then M.print("The program writes its output where it was started.\n") end
end

local function begin(session)
  if not state.launching then M.prepare("attach", session.config.name) end
  state.session, state.launching = session, false
  session.on_close[ID] = vim.schedule_wrap(function() M.ended(session) end)
  winbars()
end

--- The program has been running for a moment, so this is no step any more.
local function idle()
  state.stepping, state.queued = false, nil
  keys(false)
  values_in_code()
  if is_open() and state.tab == "debugger" then
    local inside = vim.api.nvim_get_current_win() == win.right
    if inside then vim.api.nvim_set_current_win(win.left) end
    state.tab = "console"
    layout()
  end
  M.render()
end

local function running()
  state.paused = false
  state.stop = state.stop + 1
  local stop = state.stop
  vim.defer_fn(function() if state.stop == stop and not state.paused and state.session then idle() end end, 300)
end

local function paused(session, body)
  state.paused, state.stop = true, state.stop + 1
  local thread = session.threads[session.stopped_thread_id] or {}
  state.frames, state.thread, state.threads = thread.frames or {}, thread.name, vim.tbl_count(session.threads)
  state.spock = type(body.spock) == "table" and body.spock or nil
  state.exception = state.reason and state.reason.reason == "exception" and (state.reason.text or "Exception") or nil
  state.before, state.values = state.values, {}
  state.roots, state.scope, state.watched = nil, nil, nil
  local top = session.current_frame
  if state.reason and state.reason.reason == "pause" and (not top or is_library(top)) then -- deep in some library; show who called it
    local own = vim.iter(state.frames):find(function(f) return not is_library(f) end)
    if own then
      session.current_frame = nil
      vim.schedule(function() if state.paused then select_frame(own) end end)
    end
  elseif not top and state.frames[1] then -- nothing with source
    session.current_frame = state.frames[1]
    session:_request_scopes(state.frames[1])
  end
  if state.queued then
    local next_ = state.queued
    state.queued = nil
    return vim.schedule(function() if state.paused then next_() end end)
  end
  state.stepping = false
  if state.kind == "test" and not state.tests_hidden then
    state.tests_hidden = true
    require("cafebabe.test").close()
  end
  if not state.hidden then
    if state.tab ~= "debugger" or not is_open() then
      state.tab = "debugger"
      open()
      layout()
    end
  end
  keys(true)
  M.render()
  if valid(win.left) and state.tab == "debugger" and state.frame_row then pcall(vim.api.nvim_win_set_cursor, win.left, { state.frame_row, 0 }) end
end

function M.ended(session)
  if state.session ~= session then return end
  state.session, state.paused, state.stepping, state.queued, state.entered = nil, false, false, nil, nil
  state.stop = state.stop + 1
  keys(false)
  values_in_code()
  if state.kind == "main" or state.printed then
    if is_open() then
      if vim.api.nvim_get_current_win() == win.right then vim.api.nvim_set_current_win(win.left) end
      state.tab = "console"
      layout()
    end
  else
    M.close()
  end
  M.render()
end

local guards = setmetatable({}, { __mode = "k" })

--- Other debugger front ends react to every session; ours are not for them.
local function keep_others_out()
  local listeners = dap().listeners
  for _, set in ipairs({ listeners.before, listeners.after }) do
    for _, list in pairs(set) do
      for id, f in pairs(list) do
        if type(id) == "string" and (id:find("^dapui") or id:find("^DAPClient") or id == "dap-view" or id == "nvim-dap-virtual-text") and not guards[f] then
          local guard = function(session, ...)
            if not ours(session) then return f(session, ...) end
          end
          list[id] = guard
          guards[guard] = true
        end
      end
    end
  end
end

function M.setup()
  if M.ready or not config.debug.ui then return end
  M.ready = true
  local d = dap()
  local after, before = d.listeners.after, d.listeners.before
  d.defaults.cafebabe.switchbuf = show_location
  d.defaults.cafebabe.on_output = function(_, o)
    local at = o.source and o.source.path and ("%s:%d  "):format(vim.fn.fnamemodify(o.source.path, ":t:r"), o.line or 0) or ""
    M.print("◆ " .. at .. (o.output or ""), "log")
  end
  M.exceptions()
  local function only(f)
    return function(session, ...)
      if ours(session) then f(session, ...) end
    end
  end
  before.event_initialized[ID] = only(begin)
  before.event_stopped[ID] = only(function(session, body) if session == state.session then state.reason = body end end)
  after.stackTrace[ID] = only(function(session, err, body, request)
    if session == state.session and not err and not state.paused and request.threadId == session.stopped_thread_id then paused(session, body) end
  end)
  after.scopes[ID] = only(function(session, err, body, request)
    if session ~= state.session or err or not state.paused or not session.current_frame or request.frameId ~= session.current_frame.id then return end
    state.scope = body.scopes[1].variablesReference
    for i, f in ipairs(state.frames) do if f.id == request.frameId then state.prefix = f.name .. (#state.frames - i) end end
  end)
  after.variables[ID] = only(function(session, err, body, request)
    if session ~= state.session or not state.paused or request.variablesReference ~= state.scope then return end
    state.roots = vim.tbl_map(function(v) return node(v, nil, state.scope) end, body and body.variables or {})
    evaluate_watches()
    render_vars()
    winbars()
    values_in_code()
  end)
  for _, c in ipairs({ "continue", "next", "stepIn", "stepOut", "restartFrame" }) do
    after[c][ID] = only(function(session, err)
      if session ~= state.session then return end
      if err then state.stepping = false else running() end
    end)
  end
  after.setBreakpoints[ID] = function() render_breakpoints() end
  local group = vim.api.nvim_create_augroup("cafebabe.debugger", { clear = true })
  vim.api.nvim_create_autocmd("BufEnter", { group = group, callback = map_current })
  -- Others map their keys, such as K, when a language server attaches.
  vim.api.nvim_create_autocmd("LspAttach", { group = group, callback = function() vim.defer_fn(map_current, 100) end })
end

--- Called for every session before it starts.
function M.claim()
  M.setup()
  if M.ready then keep_others_out() end
end

--- For tests: what is shown.
function M.state() return state, buf, win end

return M
