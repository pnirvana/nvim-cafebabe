--- Call and type hierarchy as a tree that loads while it is unfolded.
local config = require("cafebabe.config")
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

local ns = vim.api.nvim_create_namespace("cafebabe.hierarchy")

---@class cafebabe.HierarchyNode
---@field item table LSP hierarchy item
---@field parent? cafebabe.HierarchyNode
---@field ranges table[] places of the calls
---@field uri string file the ranges are in
---@field implementation? boolean runs in place of the abstract method above
---@field open? boolean
---@field children? cafebabe.HierarchyNode[] nil until loaded
---@field loading? boolean

--- Each kind has two directions; s switches between them.
local VIEWS = {
  callers = { label = "Callers", method = "callHierarchy/incomingCalls", key = "from", other = "callees", none = "Nothing calls it" },
  callees = { label = "Calls", method = "callHierarchy/outgoingCalls", key = "to", other = "callers", none = "It calls nothing" },
  subtypes = { label = "Subtypes", method = "typeHierarchy/subtypes", other = "supertypes", none = "No subtypes in the project" },
  supertypes = { label = "Supertypes", method = "typeHierarchy/supertypes", other = "subtypes", none = "No supertypes" },
}
local TABS = { calls = { "callers", "callees" }, types = { "subtypes", "supertypes" } }
local TYPE_KINDS = { [5] = true, [10] = true, [11] = true }

local state = { tests = true, back = {} }

local function window() return state.buf and vim.api.nvim_buf_is_valid(state.buf) and vim.fn.win_findbuf(state.buf)[1] or nil end

local function id(item) local d = item.data return table.concat({ d.k, d.o, d.n, table.concat(d.p or {}, ",") }, "|") end

--- Whether the same method is already above, so that unfolding would go round in circles.
local function recursive(node)
  local p, own = node.parent, id(node.item)
  while p do
    if id(p.item) == own then return true end
    p = p.parent
  end
  return false
end

local function chunks(node, depth)
  local item, d = node.item, node.item.data
  local mark = "  "
  if not recursive(node) and not (node.children and #node.children == 0) then mark = (node.open and config.icons.open or config.icons.closed) .. " " end
  local out = { { ("  "):rep(depth) .. mark, "CafebabeMuted" } }
  if node.implementation then out[#out + 1] = { "↳ ", "CafebabeMuted" } end
  out[#out + 1] = { item.name, d.library and "CafebabeMuted" or TYPE_KINDS[item.kind] and "Type" or d.k == "FIELD" and "Identifier" or "Function" }
  if d["in"] ~= "" then out[#out + 1] = { "  " .. d["in"] } end
  if d.pkg ~= "" then out[#out + 1] = { "  " .. d.pkg, "CafebabeMuted" } end
  if #node.ranges > 1 then out[#out + 1] = { "  ×" .. #node.ranges, "CafebabeMuted" } end
  if d.test then out[#out + 1] = { "  test", "CafebabeSkipped" } end
  if recursive(node) then out[#out + 1] = { "  ↻ see above", "CafebabeMuted" } end
  return out
end

local function bar(note)
  local out = {}
  for _, v in ipairs(TABS[state.kind]) do out[#out + 1] = (v == state.view and "%#CafebabeTitle#" or "%#CafebabeMuted#") .. VIEWS[v].label end
  local s = " " .. table.concat(out, "%#CafebabeMuted# │ ")
  if not state.tests then s = s .. "%#CafebabeMuted#   without tests" end
  if note then s = s .. "%#CafebabeRunning#   " .. note end
  return s .. "%=%#CafebabeMuted#g? keys "
end

local function render()
  local win = window()
  if not win or not state.root then return end
  local rows = {}
  local function add(node, depth)
    rows[#rows + 1] = { node = node, chunks = chunks(node, depth) }
    if not node.open or not node.children then
      if node.loading and node.open then rows[#rows + 1] = { node = node, chunks = { { ("  "):rep(depth + 2) .. "loading…", "CafebabeMuted" } } } end
      return
    end
    local hidden = 0
    for _, c in ipairs(node.children) do
      if state.tests or not c.item.data.test then add(c, depth + 1) else hidden = hidden + 1 end
    end
    if depth == 0 and #node.children == hidden then
      rows[#rows + 1] = { node = node, chunks = { { "    " .. VIEWS[state.view].none .. (hidden > 0 and " outside of tests" or ""), "CafebabeMuted" } } }
    end
  end
  add(state.root, 0)
  local cursor = vim.api.nvim_win_get_cursor(win)
  state.rows = rows
  ui.render(state.buf, ns, vim.tbl_map(function(r) return r.chunks end, rows))
  vim.api.nvim_win_set_cursor(win, { math.min(cursor[1], #rows), cursor[2] })
  vim.wo[win].winbar = bar()
end

--- Loads the next level; done(children) runs when it is there.
local function load(node, done)
  if node.children or node.loading then return done and node.children and done(node.children) end
  local view = VIEWS[state.view]
  node.loading = true
  local answered
  local client = vim.lsp.get_client_by_id(state.client)
  if not client then node.loading = false return ui.notify("The server is not running any more", vim.log.levels.WARN) end
  client:request(view.method, { item = node.item, implementations = true }, function(err, result)
    answered = true
    node.loading = false
    if err then
      node.open = false
      ui.notify(err.message, vim.log.levels.ERROR)
      return render()
    end
    node.children = {}
    for _, r in ipairs(result or {}) do
      local item = view.key and r[view.key] or r
      node.children[#node.children + 1] = {
        item = item, parent = node, ranges = r.fromRanges or {}, implementation = r.implementation,
        uri = view.key == "to" and node.item.uri or item.uri,
      }
    end
    if view ~= VIEWS.callees then -- those stay in the order of the code
      table.sort(node.children, function(a, b)
        local x, y = a.item.data, b.item.data
        if x.test ~= y.test then return y.test end
        return x.o .. a.item.name < y.o .. b.item.name
      end)
    end
    render()
    if done then done(node.children) end
  end)
  vim.defer_fn(function() if not answered then render() end end, 150) -- no flicker for quick answers
end

local function unfold(node)
  if recursive(node) then return end
  node.open = true
  load(node)
  render()
end

local function show(root, view)
  state.root, state.view = root, view
  root.open = true
  load(root)
  render()
end

local function root(item) return { item = item, ranges = {}, uri = item.uri } end

local function row()
  return state.rows and state.rows[vim.api.nvim_win_get_cursor(0)[1]]
end

local function to(node)
  for i, r in ipairs(state.rows) do if r.node == node then return pcall(vim.api.nvim_win_set_cursor, 0, { i, 0 }) end end
end

--- Shows a place in the code, where LSP counts columns in UTF-16.
local function jump(uri, range, stay)
  local back = vim.api.nvim_get_current_win()
  ui.open(vim.uri_to_fname(uri), range.start.line + 1)
  local line = vim.api.nvim_get_current_line()
  pcall(vim.api.nvim_win_set_cursor, 0, { range.start.line + 1, vim.str_byteindex(line, "utf-16", range.start.character, false) })
  if not stay then return end
  local buf = vim.api.nvim_get_current_buf()
  local last = vim.str_byteindex(line, "utf-16", range["end"].line == range.start.line and range["end"].character or #line, false)
  vim.api.nvim_buf_clear_namespace(buf, ns, 0, -1)
  pcall(vim.api.nvim_buf_set_extmark, buf, ns, range.start.line, vim.api.nvim_win_get_cursor(0)[2], { end_col = last, hl_group = "IncSearch" })
  vim.defer_fn(function() if vim.api.nvim_buf_is_valid(buf) then vim.api.nvim_buf_clear_namespace(buf, ns, 0, -1) end end, 1500)
  vim.api.nvim_set_current_win(back)
end

local function declaration(stay)
  local r = row()
  if r then jump(r.node.item.uri, r.node.item.selectionRange, stay) end
end

--- The call for a caller, the method itself for something that is called.
local function go()
  local r = row()
  if not r then return end
  if state.view == "callers" and r.node.ranges[1] then return jump(r.node.uri, r.node.ranges[1]) end
  declaration()
end

--- Shows the calls one after the other while the cursor stays here.
local function peek()
  local r = row()
  if not r then return end
  local n = r.node
  if #n.ranges == 0 then return declaration(true) end
  n.shown = (n.shown or 0) % #n.ranges + 1
  jump(n.uri, n.ranges[n.shown], true)
  if #n.ranges > 1 then vim.wo[window()].winbar = bar(("call %d of %d"):format(n.shown, #n.ranges)) end
end

local function rebase(item, view)
  vim.api.nvim_win_set_cursor(0, { 1, 0 })
  show(root(item), view)
end

local function ensure_window()
  if not state.buf or not vim.api.nvim_buf_is_valid(state.buf) then
    state.buf = ui.scratch("cafebabe-hierarchy")
    ui.keymaps(state.buf, {
      { "<cr>", go, "Go to the call or declaration" },
      { "gd", function() declaration() end, "Go to the declaration" },
      { "p", peek, "Show the call, again for the next one; the cursor stays here" },
      { { "<tab>", "o", "za" }, function()
        local r = row()
        if not r then return end
        if r.node.open then r.node.open = false render() to(r.node) else unfold(r.node) end
      end, "Fold or unfold" },
      { { "l", "zo" }, function() local r = row() if r then unfold(r.node) end end, "Unfold" },
      { { "h", "zc" }, function()
        local r = row()
        if not r then return end
        local n = r.node.open and r.node or r.node.parent
        if n then n.open = false render() to(n) end
      end, "Fold, or fold the entry above" },
      { "s", function() rebase(state.root.item, VIEWS[state.view].other) end, "Switch direction: callers and calls, subtypes and supertypes" },
      { "b", function()
        local r = row()
        if not r or r.node == state.root then return end
        state.back[#state.back + 1] = { state.root, state.view }
        rebase(r.node.item, state.view)
      end, "Start from this entry" },
      { "<bs>", function()
        local last = table.remove(state.back)
        if last then vim.api.nvim_win_set_cursor(0, { 1, 0 }) show(last[1], last[2]) end
      end, "Back to the previous start" },
      { "t", function() state.tests = not state.tests render() end, "With or without tests" },
      { "R", function() M.refresh() end, "Read again" },
      { "q", "<cmd>close<cr>", "Close" },
    })
  end
  local win = window()
  if win then return vim.api.nvim_set_current_win(win) end
  vim.cmd("botright " .. config.hierarchy.width .. "vsplit")
  vim.api.nvim_win_set_buf(0, state.buf)
  ui.window_options(0)
  vim.wo.winfixwidth = true
end

--- Reads the tree again from the symbol it starts at, which may have moved.
function M.refresh()
  local item, client = state.root.item, vim.lsp.get_client_by_id(state.client)
  if not client then return ui.notify("The server is not running any more", vim.log.levels.WARN) end
  client:request("cafebabe/hierarchyItem", { item = item }, function(err, fresh)
    if err or not fresh or fresh == vim.NIL then return ui.notify(item.name .. " does not exist any more", vim.log.levels.WARN) end
    show(root(fresh), state.view)
  end)
end

---@param kind "calls"|"types"
local function open(kind)
  local client = server.client()
  if not client then return ui.notify("cafebabe is not running in this buffer", vim.log.levels.WARN) end
  local method = kind == "types" and "textDocument/prepareTypeHierarchy" or "textDocument/prepareCallHierarchy"
  local win = vim.api.nvim_get_current_win()
  client:request(method, vim.lsp.util.make_position_params(0, client.offset_encoding), function(err, items)
    if err then return ui.notify(err.message, vim.log.levels.ERROR) end
    local item = items and items[1]
    if not item then return ui.notify("Nothing here has a hierarchy", vim.log.levels.WARN) end
    if vim.api.nvim_win_is_valid(win) then vim.api.nvim_set_current_win(win) end
    state.client, state.kind, state.back = client.id, kind, {}
    state.root = nil
    ensure_window()
    vim.api.nvim_win_set_cursor(0, { 1, 0 })
    local start = root(item)
    start.open = true
    state.root, state.view = start, TABS[kind][1]
    render()
    load(start, function(children)
      -- A type without subtypes is asked about for what it inherits from.
      if kind == "types" and #children == 0 and state.root == start then show(root(item), "supertypes") end
    end)
  end)
end

function M.calls() open("calls") end
function M.types() open("types") end

--- For tests.
function M.state() return state end

return M
