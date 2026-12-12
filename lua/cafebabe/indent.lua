--- Indentation while typing Groovy when code below Spock labels is indented (format.groovy.indent_labels).
local M = {}

local LABELS = { given = true, setup = true, when = true, ["then"] = true, expect = true, where = true, cleanup = true, ["and"] = true, combined = true, filter = true }

local function label(text)
  local w = text:match("^%s*(%l+)%s*:")
  return w ~= nil and LABELS[w] == true
end

--- Line without a trailing comment.
local function code(lnum) return (vim.fn.getline(lnum):gsub("%s+//.*$", ""):gsub("%s+$", "")) end

function M.expr()
  local lnum = vim.v.lnum
  local text = vim.fn.getline(lnum)
  local prev = vim.fn.prevnonblank(lnum - 1)
  if prev == 0 then return 0 end
  local closer = text:match("^%s*([%]%)}])")
  if closer then
    local pairs_ = { ["}"] = { "{", "}" }, [")"] = { "(", ")" }, ["]"] = { "\\[", "\\]" } }
    local view = vim.fn.winsaveview()
    vim.fn.cursor(lnum, #text:match("^%s*") + 1)
    local open = vim.fn.searchpair(pairs_[closer][1], "", pairs_[closer][2], "bnW")
    vim.fn.winrestview(view)
    return open > 0 and vim.fn.indent(open) or -1
  end
  local sw = vim.fn.shiftwidth()
  local before = code(prev)
  local opens = before:match("[{%(%[]$") or before:match("{[^{}]*%->$")
  if label(text) and not before:match(",$") then
    -- Same column as the previous label of the method, or one step into its body.
    for l = prev, 1, -1 do
      local s = vim.fn.getline(l)
      if label(s) then return vim.fn.indent(l) end
      if s:match("^%s*def%s.*{%s*$") or s:match("^%s*void%s.*{%s*$") then return vim.fn.indent(l) + sw end
    end
    return -1
  end
  -- A colon typed anywhere else must not move the line.
  if vim.api.nvim_get_mode().mode:match("^i") and text:match("%S") and text:sub(vim.fn.col(".") - 1, vim.fn.col(".") - 1) == ":" then return -1 end
  if opens or label(before) then return vim.fn.indent(prev) + sw end
  return vim.fn.indent(prev)
end

function M.attach(buf)
  vim.bo[buf].indentexpr = "v:lua.require'cafebabe.indent'.expr()"
  vim.bo[buf].indentkeys = "0{,0},0),0],!^F,o,O,<:>"
end

return M
