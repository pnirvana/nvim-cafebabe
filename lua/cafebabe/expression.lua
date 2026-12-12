--- One-line input for an expression, with completion for the place where the program stands.
local ui = require("cafebabe.ui")

local M = {}

local KINDS = { [2] = "method", [5] = "field", [6] = "variable", [7] = "class", [8] = "interface", [10] = "property", [13] = "enum", [14] = "", [20] = "constant", [21] = "constant" }

local function visible() return vim.fn.pumvisible() == 1 end

---@class cafebabe.Place
---@field path string
---@field line integer first line of the code the expression belongs to, from 1
---@field names? {name: string, type: string?}[] variables that exist there whatever the source says

---@param o {title: string, default: string?, place: cafebabe.Place?}
---@param done fun(text: string) not called when the input is left
function M.ask(o, done)
  local back = vim.api.nvim_get_current_win()
  local b = vim.api.nvim_create_buf(false, true)
  vim.bo[b].bufhidden = "wipe"
  vim.b[b].completion = false -- blink.cmp
  vim.b[b].copilot_enabled = false
  vim.bo[b].filetype = "cafebabe-expression"
  vim.bo[b].completeopt = "menuone,noselect"
  vim.api.nvim_buf_set_lines(b, 0, -1, false, { ((o.default or ""):gsub("%s*\n%s*", " ")) })
  local path = o.place and o.place.path
  pcall(vim.treesitter.start, b, path and path:match("%.java$") and "java" or "groovy")
  local width = math.max(50, math.min(#(o.default or "") + 20, vim.o.columns - 10))
  local w = vim.api.nvim_open_win(b, true, { relative = "cursor", row = 1, col = 0, width = width, height = 1, style = "minimal", border = "rounded", title = " " .. o.title .. " " })
  vim.wo[w].wrap = false
  pcall(function() require("cmp").setup.buffer({ enabled = false }) end)

  local closed = false
  local function close(text)
    if closed then return end
    closed = true
    vim.cmd("stopinsert")
    if vim.api.nvim_win_is_valid(w) then vim.api.nvim_win_close(w, true) end
    if vim.api.nvim_win_is_valid(back) then vim.api.nvim_set_current_win(back) end
    if text and text ~= "" then vim.schedule(function() done(text) end) end
  end
  local function submit() close(vim.trim(vim.api.nvim_buf_get_lines(b, 0, 1, false)[1] or "")) end

  local asked = 0
  local function complete()
    if not path then return end
    local line, col = vim.api.nvim_get_current_line(), vim.api.nvim_win_get_cursor(w)[2]
    local before = line:sub(1, col)
    local word = before:match("[%w_$]*$")
    local member = before:sub(1, col - #word):match("%.%s*$") ~= nil
    asked = asked + 1
    local this = asked
    if word == "" and not member or word:match("^%d") then
      if visible() then vim.fn.complete(col + 1, {}) end
      return
    end
    require("cafebabe.server").request("cafebabe/completeExpression", { uri = vim.uri_from_fname(path), line = o.place.line - 1, text = line, col = col }, function(r)
      if closed or this ~= asked or vim.fn.mode() ~= "i" then return end
      local items, seen = {}, {}
      if not member then
        for _, v in ipairs(o.place.names or {}) do
          if vim.startswith(v.name:lower(), word:lower()) then
            seen[v.name] = true
            items[#items + 1] = { word = v.name, kind = "variable", menu = v.type or "", dup = 1 }
          end
        end
      end
      for _, i in ipairs(r or {}) do
        if not seen[i.word] then items[#items + 1] = { word = i.word, abbr = i.label, kind = KINDS[i.kind] or "", menu = i.type or "", dup = 1 } end
      end
      if #items > 0 or visible() then vim.fn.complete(col - #word + 1, items) end
    end)
  end

  vim.api.nvim_create_autocmd({ "TextChangedI", "TextChangedP" }, { buffer = b, callback = function()
    if visible() and vim.fn.complete_info({ "selected" }).selected ~= -1 then return end -- moving through the list
    complete()
  end })
  vim.api.nvim_create_autocmd("WinLeave", { buffer = b, callback = function() vim.schedule(close) end })

  local function map(mode, lhs, rhs, expr) vim.keymap.set(mode, lhs, rhs, { buffer = b, nowait = true, silent = true, expr = expr, replace_keycodes = expr }) end
  map({ "n", "i" }, "<cr>", submit)
  map("n", "<esc>", function() close() end)
  map("n", "q", function() close() end)
  map("i", "<c-c>", function() close() end)
  map("i", "<tab>", function() if visible() then return "<c-n>" end vim.schedule(complete) return "" end, true)
  map("i", "<s-tab>", function() return visible() and "<c-p>" or "" end, true)
  map("i", "<down>", function() return visible() and "<c-n>" or "" end, true)
  map("i", "<up>", function() return visible() and "<c-p>" or "" end, true)
  map("i", "<c-space>", function() vim.schedule(complete) return "" end, true)
  vim.cmd("startinsert!")
end

return M
