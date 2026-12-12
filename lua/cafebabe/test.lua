--- Test runner front end: signs, result tree, output, diagnostics.
local config = require("cafebabe.config")
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

local signs = vim.api.nvim_create_namespace("cafebabe.test.signs")
local marks = vim.api.nvim_create_namespace("cafebabe.test.tree")
local failures = vim.api.nvim_create_namespace("cafebabe.test.failures")

local run ---@type table? current or last run
local results = {} ---@type table<string, {status: string, node: table}> "class#method" or class -> last result
local watch = false
local panel = {} ---@type {tree: integer?, out: integer?, rows: table?, only_failed: boolean?}

local HL = { passed = "CafebabePassed", failed = "CafebabeFailed", skipped = "CafebabeSkipped", running = "CafebabeRunning", run = "CafebabeRun", pending = "CafebabeMuted" }

local function icon(status) return config.icons[status] or config.icons.skipped, HL[status] or "CafebabeMuted" end

-- ---------------------------------------------------------------- tests in the buffer

local function discover(buf, cb)
  local c = vim.lsp.get_clients({ name = "cafebabe", bufnr = buf })[1]
  if not c then return end
  c:request("cafebabe/tests", { uri = vim.uri_from_bufnr(buf) }, function(_, r)
    if r and r ~= vim.NIL and vim.api.nvim_buf_is_valid(buf) then cb(r) end
  end, buf)
end

local function key(t) return t.kind == "class" and t.class or t.class .. "#" .. t.name end

function M.refresh_signs(buf)
  if not config.test.signs or not vim.api.nvim_buf_is_loaded(buf) then return end
  discover(buf, function(tests)
    vim.api.nvim_buf_clear_namespace(buf, signs, 0, -1)
    local function walk(list)
      for _, t in ipairs(list) do
        local r = results[key(t)]
        local i, hl = icon(r and r.status or "run")
        pcall(vim.api.nvim_buf_set_extmark, buf, signs, t.line, 0, { sign_text = i, sign_hl_group = hl, priority = 5 })
        walk(t.children or {})
      end
    end
    walk(tests)
  end)
end

local function refresh_all()
  for _, b in ipairs(vim.api.nvim_list_bufs()) do
    if vim.api.nvim_buf_is_loaded(b) and (vim.bo[b].filetype == "java" or vim.bo[b].filetype == "groovy") then M.refresh_signs(b) end
  end
end

--- Innermost test or test class around the cursor.
local function nearest(cb)
  local line = vim.api.nvim_win_get_cursor(0)[1] - 1
  discover(vim.api.nvim_get_current_buf(), function(tests)
    local best = tests[1]
    local function walk(list)
      for _, t in ipairs(list) do
        -- Annotations above the name still belong to the test.
        if line >= t.line - 3 and line <= t.endLine and (not best or line >= t.line or t.kind == "method") then
          if line >= t.line or best.kind ~= "method" then best = t end
          walk(t.children or {})
        end
      end
    end
    walk(tests)
    if best then cb(best, tests) else ui.notify("No tests in this file", vim.log.levels.WARN) end
  end)
end

-- ---------------------------------------------------------------- running

local last ---@type table?

--- spec: request parameters for cafebabe/test plus `title`
function M.start(spec, opts)
  opts = opts or {}
  vim.cmd("silent! wall")
  last = spec
  local p = vim.tbl_extend("force", { jvmArgs = config.test.jvm_args, debug = opts.debug or false }, spec)
  p.title = nil
  if run and run.status == "running" and run.id then server.request("cafebabe/stop", { run = run.id }) end
  run = { title = spec.title, status = "running", nodes = {}, roots = {}, log = {}, started = vim.uv.hrtime(), closed = {}, early = {}, module = spec.module, file = spec.file }
  local this = run
  if config.test.open == "always" then M.open() end
  M.render()
  server.request("cafebabe/test", p, function(r)
    if this ~= run then return end
    if not r.ok then
      this.status = "failed"
      require("cafebabe.build").problems(r.build)
      M.render()
      return ui.notify("Tests did not run: the build failed", vim.log.levels.ERROR)
    end
    this.id = r.run
    this.module = r.module
    require("cafebabe.build").problems({ ok = true, problems = {} })
    local early = this.early
    this.early = {}
    for _, e in ipairs(early) do M.event(e) end
    if r.port then
      require("cafebabe.debugger").prepare("test", spec.title)
      this.debug = config.debug.ui
      require("cafebabe.dap").attach(r.port, spec.title, true)
    end
  end)
end

local function file() return vim.api.nvim_buf_get_name(0) end

local function single(t)
  if t.kind == "class" then return { title = t.name, file = file(), classes = { t.class } } end
  return { title = t.name, file = file(), methods = { t.class .. "#" .. t.name } }
end

--- An abstract class runs through the classes that extend it; asks which if there are several.
local function concrete(t, opts)
  server.request("cafebabe/testClasses", { uri = vim.uri_from_bufnr(0), type = t.class }, function(list)
    if not list or #list == 0 then return ui.notify(t.class:match("[^.]+$") .. " is abstract and no class extends it", vim.log.levels.WARN) end
    local function start(classes)
      local names = vim.tbl_map(function(c) return t.kind == "class" and c.class or c.class .. "#" .. t.name end, classes)
      local title = #classes == 1 and classes[1].name or t.class:match("[^.]+$")
      if t.kind ~= "class" then title = title .. ": " .. t.name end
      M.start({ title = title, file = classes[1].file, [t.kind == "class" and "classes" or "methods"] = names }, opts)
    end
    if #list == 1 then return start(list) end
    local same = vim.iter(list):all(function(c) return c.module == list[1].module end)
    local items = vim.list_extend(same and { { all = true } } or {}, list)
    vim.ui.select(items, { prompt = "Run in", kind = "cafebabe", format_item = function(c) return c.all and ("All %d classes"):format(#list) or c.name end }, function(c)
      if c then start(c.all and list or { c }) end
    end)
  end)
end

function M.nearest(opts)
  nearest(function(t) if t.abstract then concrete(t, opts) else M.start(single(t), opts) end end)
end

function M.file(opts)
  nearest(function(_, tests)
    local own = vim.tbl_filter(function(t) return not t.abstract end, tests)
    if #own == 0 then return concrete(tests[1], opts) end
    tests = own
    M.start({ title = vim.fn.expand("%:t:r"), file = file(), classes = vim.tbl_map(function(t) return t.class end, tests) }, opts)
  end)
end

function M.module(opts) M.start({ title = "All tests", file = file(), all = true }, opts) end

function M.package(opts)
  local pkg
  for _, l in ipairs(vim.api.nvim_buf_get_lines(0, 0, 50, false)) do pkg = pkg or l:match("^%s*package%s+([%w_.]+)") end
  if not pkg then return ui.notify("This file has no package", vim.log.levels.WARN) end
  M.start({ title = pkg, file = file(), package = pkg }, opts)
end

function M.last(opts)
  if last then M.start(last, opts) else M.nearest(opts) end
end

--- Reruns exactly what failed, down to single iterations.
function M.failed(opts)
  if not run then return ui.notify("No test run yet", vim.log.levels.WARN) end
  local uids = {}
  for id, n in pairs(run.nodes) do
    if n.status == "failed" and n.own then
      local covered = false
      for _, c in ipairs(n.children) do covered = covered or run.nodes[c].status == "failed" end
      if not covered then uids[#uids + 1] = id end
    end
  end
  if #uids == 0 then return ui.notify("Nothing failed") end
  M.start({ title = "Failed tests", module = run.module, uids = uids }, opts)
end

function M.stop()
  if run and run.status == "running" and run.id then server.request("cafebabe/stop", { run = run.id }) end
end

function M.toggle_watch()
  watch = not watch
  ui.notify(watch and "Rerunning the last test on every save" or "No longer watching")
end

function M.saved() if watch and last then M.start(last) end end

-- ---------------------------------------------------------------- events

local function rollup(n)
  -- A container is as bad as its worst child.
  while n do
    local worst = n.own
    for _, c in ipairs(n.children) do
      local s = run.nodes[c].status
      if s == "failed" or s == "running" and worst ~= "failed" then worst = s end
    end
    n.status = worst or n.status
    n = n.parent and run.nodes[n.parent]
  end
end

local function fail_line(n)
  local cls = n.home and n.home:gsub("%$.*", "")
  local simple = cls and cls:gsub("^.*%.", "")
  for l in (n.trace or ""):gmatch("[^\n]+") do
    local f, line = l:match("at .*%(([%w_$]+)%.%a+:(%d+)%)")
    if f and f == simple then return tonumber(line) end
  end
end

local scheduled = false
local function redraw()
  if scheduled then return end
  scheduled = true
  vim.defer_fn(function() scheduled = false M.render() end, 60)
end

local function finished()
  run.ms = (vim.uv.hrtime() - run.started) / 1e6
  local bad, good, skipped = 0, 0, 0
  for _, n in pairs(run.nodes) do
    if n.status == "running" then n.status = "skipped" end
    if #n.children == 0 and not n.container then
      if n.status == "failed" then bad = bad + 1 elseif n.status == "passed" then good = good + 1 else skipped = skipped + 1 end
    elseif n.own == "failed" then bad = bad + 1 end
  end
  run.passed, run.failed, run.skipped = good, bad, skipped
  run.status = (bad > 0 or run.error) and "failed" or "passed"
  -- Failures as diagnostics on the failing line.
  vim.diagnostic.reset(failures)
  local by_file = {}
  for _, n in pairs(run.nodes) do
    local line = n.own == "failed" and n.class and fail_line(n)
    if line then
      local cls = n.home:gsub("%$.*", "")
      by_file[cls] = by_file[cls] or {}
      table.insert(by_file[cls], { lnum = line - 1, col = 0, severity = vim.diagnostic.severity.ERROR, source = "test", message = n.name .. "\n" .. (n.message or n.type or "failed") })
    end
  end
  for cls, ds in pairs(by_file) do
    server.request("cafebabe/locate", { class = cls }, function(r)
      local b = r and vim.fn.bufadd(r.path)
      if b then vim.fn.bufload(b) vim.diagnostic.set(failures, b, ds) end
    end)
  end
  refresh_all()
  local text = ("%d passed"):format(good) .. (bad > 0 and (", %d failed"):format(bad) or "") .. (skipped > 0 and (", %d skipped"):format(skipped) or "")
  ui.notify(run.error or (good + bad + skipped == 0 and "No tests were found" or text), run.status == "failed" and vim.log.levels.ERROR or good + bad + skipped == 0 and vim.log.levels.WARN or nil)
  if run.status == "failed" and config.test.open ~= "never" then M.open() end
  M.render()
  if run.status == "failed" then M.next_failure(true) end
  vim.api.nvim_exec_autocmds("User", { pattern = "CafebabeTestDone", data = { passed = good, failed = bad, skipped = skipped } })
end

function M.event(e)
  if not run then return end
  if not run.id then run.early[#run.early + 1] = e return end -- raced the reply to the request
  if e.run ~= run.id then return end
  local n = e.id and run.nodes[e.id]
  if e.event == "test" then
    if n then return end
    n = { id = e.id, parent = run.nodes[e.parent] and e.parent or nil, name = e.name, class = e.class, home = type(e.home) == "string" and e.home or e.class, method = e.method, container = e.container, children = {}, status = "pending" }
    run.nodes[e.id] = n
    table.insert(n.parent and run.nodes[n.parent].children or run.roots, e.id)
  elseif e.event == "start" and n then
    n.status = "running"
  elseif e.event == "finish" and n then
    n.own, n.status, n.ms = e.status, e.status, e.ms
    n.type, n.message, n.trace, n.expected, n.actual = e.type, e.message, e.trace, e.expected, e.actual
    if e.trace then run.log[#run.log + 1] = { id = e.id, text = e.trace:gsub("%s*$", "") .. "\n", err = true } end
    rollup(n)
    if n.class then
      local k = n.method and n.class .. "#" .. n.method or n.class
      -- Iterations share their method's entry; one failure marks it.
      local m = n.parent and run.nodes[n.parent]
      if not (m and m.method == n.method and n.method) then
        results[k] = { status = n.status, node = n }
        -- The feature of a base class has one entry for all the classes that run it.
        local h = n.home ~= n.class and n.method and n.home .. "#" .. n.method
        local before = h and results[h]
        if h and not (before and before.run == run.id and before.status == "failed") then results[h] = { status = n.status, node = n, run = run.id } end
      end
    end
  elseif e.event == "out" then
    run.log[#run.log + 1] = { id = e.id, text = e.text, err = e.err }
    if run.debug then require("cafebabe.debugger").print(e.text, e.err and "err" or nil) end
  elseif e.event == "error" then
    run.error = e.message or e.text
    run.log[#run.log + 1] = { text = (e.trace or run.error or "") .. "\n", err = true }
  elseif e.event == "done" then
    if vim.tbl_isempty(run.nodes) and e.code ~= 0 and not run.error then run.error = "The test JVM exited with code " .. e.code end
    return finished()
  end
  redraw()
end

-- ---------------------------------------------------------------- window

local function node_at_cursor()
  local w = panel.tree and vim.fn.win_findbuf(panel.tree)[1]
  return w and panel.rows and panel.rows[vim.api.nvim_win_get_cursor(w)[1]]
end

local function show_output()
  if not panel.out or not vim.api.nvim_buf_is_valid(panel.out) or not run then return end
  local n = node_at_cursor()
  local lines = {}
  local pending = ""
  for _, l in ipairs(run.log) do
    if not n or l.id and vim.startswith(l.id, n.id) then pending = pending .. l.text end
  end
  if n and (n.expected or n.actual) then pending = ("Expected: %s\nActual:   %s\n\n"):format(vim.trim(n.expected or ""), vim.trim(n.actual or "")) .. pending end
  for l in vim.gsplit(pending:gsub("\r", ""):gsub("\n$", ""), "\n") do lines[#lines + 1] = l end
  vim.bo[panel.out].modifiable = true
  vim.api.nvim_buf_set_lines(panel.out, 0, -1, false, lines)
  vim.bo[panel.out].modifiable = false
end

local function duration(ms) return not ms and "" or ms < 1000 and ("  %d ms"):format(ms) or ("  %.1f s"):format(ms / 1000) end

function M.render()
  if not panel.tree or not vim.api.nvim_buf_is_valid(panel.tree) or not run then return end
  local i, hl = icon(run.status)
  local summary = run.status == "running" and "running" or ("%d passed, %d failed, %d skipped"):format(run.passed or 0, run.failed or 0, run.skipped or 0)
  local lines, rows = { { { i .. " ", hl }, { run.title or "Tests", "CafebabeTitle" }, { "  " .. summary .. duration(run.ms), "CafebabeMuted" } } }, {}
  local function walk(id, depth)
    local n = run.nodes[id]
    if panel.only_failed and n.status ~= "failed" and n.status ~= "running" then return end
    local kids = #n.children > 0
    -- Engines are noise unless several ran tests.
    if depth == 0 and not n.class and (not kids or #run.roots == 1 or true) then
      if n.own == "failed" then goto show end
      for _, c in ipairs(n.children) do walk(c, 0) end
      return
    end
    ::show::
    if run.closed[id] == nil and kids and n.status == "passed" and n.method then run.closed[id] = true end
    local ic, h = icon(n.status)
    rows[#lines + 1] = n
    lines[#lines + 1] = {
      { (" "):rep(depth * 2) .. (kids and (run.closed[id] and config.icons.closed or config.icons.open) or " ") .. " ", "CafebabeMuted" },
      { ic .. " ", h }, { n.name }, { duration(n.ms), "CafebabeMuted" },
    }
    if kids and not run.closed[id] then for _, c in ipairs(n.children) do walk(c, depth + 1) end end
  end
  for _, id in ipairs(run.roots) do walk(id, 0) end
  panel.rows = rows
  ui.render(panel.tree, marks, lines)
  show_output()
end

local function jump(n)
  if not n or not n.class then return end
  local line = n.own == "failed" and fail_line(n)
  server.request("cafebabe/locate", { class = n.home }, function(r)
    if not r then return end
    ui.open(r.path, line)
    if line then return end
    local buf = vim.api.nvim_get_current_buf()
    vim.defer_fn(function()
      discover(buf, function(tests)
        local function walk(list)
          for _, t in ipairs(list) do
            if t.class == n.home and (t.name == n.method or not n.method and t.kind == "class") then pcall(vim.api.nvim_win_set_cursor, 0, { t.line + 1, 0 }) vim.cmd("normal! ^zz") return true end
            if walk(t.children or {}) then return true end
          end
        end
        walk(tests)
      end)
    end, 50)
  end)
end

function M.next_failure(first)
  local w = panel.tree and vim.fn.win_findbuf(panel.tree)[1]
  if not w then return end
  local at = first and 1 or vim.api.nvim_win_get_cursor(w)[1]
  local count = vim.api.nvim_buf_line_count(panel.tree)
  for k = 1, count do
    local l = (at + k - 1) % count + 1
    local n = panel.rows[l]
    if n and n.own == "failed" and (#n.children == 0 or run.closed[n.id]) then
      vim.api.nvim_win_set_cursor(w, { l, 0 })
      return show_output()
    end
  end
end

local function rerun(opts)
  local n = node_at_cursor()
  if not n then return M.last(opts) end
  M.start({ title = n.name, module = run.module, uids = { n.id } }, opts)
end

local function diff()
  local n = node_at_cursor()
  if not n or not n.expected then return ui.notify("This test has no expected and actual values") end
  vim.cmd.tabnew()
  for k, side in ipairs({ "expected", "actual" }) do
    if k == 2 then vim.cmd("rightbelow vsplit") end
    local b = vim.api.nvim_create_buf(false, true)
    vim.api.nvim_buf_set_lines(b, 0, -1, false, vim.split(n[side] or "", "\n"))
    vim.api.nvim_win_set_buf(0, b)
    vim.bo[b].bufhidden = "wipe"
    vim.wo.winbar = side
    vim.cmd.diffthis()
    vim.keymap.set("n", "q", "<cmd>tabclose<cr>", { buffer = b })
  end
end

local function create_buffers()
  panel.tree, panel.out = ui.scratch("cafebabe-tests"), ui.scratch("cafebabe-output")
  ui.keymaps(panel.tree, {
    { "<cr>", function() jump(node_at_cursor()) end, "Go to test or failure" },
    { { "<tab>", "za" }, function()
      local n = node_at_cursor()
      if n then run.closed[n.id] = not run.closed[n.id] M.render() end
    end, "Fold or unfold" },
    { "r", function() rerun() end, "Run test under cursor" },
    { "d", function() rerun({ debug = true }) end, "Debug test under cursor" },
    { "R", function() M.last() end, "Run everything again" },
    { "f", function() M.failed() end, "Run failed tests" },
    { "F", function() panel.only_failed = not panel.only_failed M.render() end, "Show only failures" },
    { "]f", function() M.next_failure() end, "Next failure" },
    { "D", diff, "Compare expected and actual" },
    { "S", M.stop, "Stop" },
    { "q", M.close, "Close" },
  })
  ui.keymaps(panel.out, {
    { "<cr>", function() ui.follow(vim.api.nvim_get_current_line()) end, "Go to source of stack frame" },
    { "q", M.close, "Close" },
  })
  vim.api.nvim_create_autocmd("CursorMoved", { buffer = panel.tree, callback = show_output })
  vim.api.nvim_buf_call(panel.out, function()
    vim.cmd([[syntax match CafebabeMuted /^\s*at .*$/ | syntax match CafebabeFailed /^\S*\(Exception\|Error\|Failure\)\>.*$/]])
  end)
end

function M.open(focus)
  if not (panel.tree and vim.api.nvim_buf_is_valid(panel.tree) and vim.api.nvim_buf_is_valid(panel.out)) then create_buffers() end
  local w = vim.fn.win_findbuf(panel.tree)[1]
  if not w or vim.api.nvim_win_get_tabpage(w) ~= vim.api.nvim_get_current_tabpage() then
    M.close()
    local back = vim.api.nvim_get_current_win()
    vim.cmd("botright " .. config.test.height .. "split")
    w = vim.api.nvim_get_current_win()
    vim.api.nvim_win_set_buf(w, panel.tree)
    ui.window_options(w)
    vim.cmd("rightbelow vsplit")
    vim.api.nvim_win_set_buf(0, panel.out)
    ui.window_options(0)
    vim.wo.wrap = true
    vim.api.nvim_win_set_width(w, math.floor(vim.o.columns * 0.4))
    vim.api.nvim_set_current_win(back)
  end
  if focus then vim.api.nvim_set_current_win(w) end
  M.render()
end

function M.close()
  for _, b in ipairs({ panel.tree or -1, panel.out or -1 }) do
    for _, w in ipairs(b > 0 and vim.fn.win_findbuf(b) or {}) do pcall(vim.api.nvim_win_close, w, true) end
  end
end

function M.toggle()
  if panel.tree and vim.fn.win_findbuf(panel.tree)[1] then M.close() else M.open(true) end
end

--- Output of the test under the cursor, in a float.
function M.output()
  if not run then return ui.notify("No test run yet", vim.log.levels.WARN) end
  nearest(function(t)
    local r = results[key(t)]
    local text = ""
    for _, l in ipairs(run.log) do if r and l.id and vim.startswith(l.id, r.node.id) then text = text .. l.text end end
    if text == "" then return ui.notify("No output from " .. t.name) end
    local _, w = vim.lsp.util.open_floating_preview(vim.split(text:gsub("\n$", ""), "\n"), "text", { border = "rounded", title = " " .. t.name .. " ", focus_id = "cafebabe-output", max_width = math.floor(vim.o.columns * 0.8), max_height = math.floor(vim.o.lines * 0.6) })
    vim.api.nvim_set_current_win(w)
  end)
end

-- ---------------------------------------------------------------- navigation

--- Opens the test for a class or the class for a test.
function M.alternate()
  server.request("cafebabe/counterpart", { uri = vim.uri_from_bufnr(0) }, function(r)
    if not r or #r == 0 then
      vim.ui.select({ "Yes", "No" }, { prompt = "There is no test for this class. Create one?" }, function(a) if a == "Yes" then M.create() end end)
    elseif #r == 1 then vim.cmd.edit(vim.fn.fnameescape(r[1]))
    else
      vim.ui.select(r, { prompt = "Go to", format_item = function(p) return vim.fn.fnamemodify(p, ":t") end }, function(p) if p then vim.cmd.edit(vim.fn.fnameescape(p)) end end)
    end
  end)
end

function M.create(type)
  server.request("cafebabe/createTest", { uri = vim.uri_from_bufnr(0), type = type }, function(r)
    if not r.exists then
      vim.fn.mkdir(vim.fs.dirname(r.path), "p")
      vim.fn.writefile(vim.split(r.text:gsub("\n$", ""), "\n"), r.path)
      server.request("cafebabe/rescan", vim.empty_dict())
    end
    vim.cmd.edit(vim.fn.fnameescape(r.path))
  end)
end

return M
