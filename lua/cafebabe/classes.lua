--- Finds classes by name in the project, its dependencies and the JDK.
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

local function open(item, uri)
  server.request("cafebabe/class", { class = item.class, uri = uri }, function(loc)
    if not loc then return ui.notify("No source or bytecode found for " .. item.class, vim.log.levels.WARN) end
    ui.open(vim.uri_to_fname(loc.uri), loc.range.start.line + 1, loc.range.start.character)
  end)
end

--- Live search in snacks.nvim's picker.
local function live(query, uri, client)
  Snacks.picker({
    title = "Classes",
    live = true,
    supports_live = true,
    search = query,
    need_search = true,
    layout = { preset = "select" },
    matcher = { sort_empty = false },
    finder = function(_, ctx)
      local search = ctx.filter.search
      if search == "" then return {} end
      return function(cb)
        local result, done
        local async = ctx.async
        local id
        vim.schedule(function()
          if async:aborted() then return end
          local _
          _, id = client:request("cafebabe/classes", { query = search }, function(_, r)
            result, done = r, true
            async:resume()
          end)
        end)
        async:on("abort", vim.schedule_wrap(function() if id and not done then client:cancel_request(id) end end))
        while not done do async:suspend() end
        for i, x in ipairs(result or {}) do cb({ text = x.class, idx = i, class = x.class, name = x.name, package = x.package, from = x.from }) end
      end
    end,
    format = function(item)
      return { { item.name, "Type" }, { "  " }, { item.package, "Comment" }, { "  " }, { item.from, "CafebabeMuted", virtual = true } }
    end,
    confirm = function(picker, item)
      picker:close()
      if item then vim.schedule(function() open(item, uri) end) end
    end,
  })
end

---@param query? string searched at once, without asking
function M.find(query)
  local client = server.client()
  if not client then return ui.notify("cafebabe is not running", vim.log.levels.WARN) end
  local uri = vim.uri_from_bufnr(0)
  if _G.Snacks and Snacks.config and Snacks.config.picker and Snacks.config.picker.enabled ~= false then return live(query, uri, client) end
  local function ask(q)
    if not q or q == "" then return end
    server.request("cafebabe/classes", { query = q }, function(list)
      if not list or #list == 0 then return ui.notify("No class matches " .. q, vim.log.levels.WARN) end
      vim.ui.select(list, {
        prompt = "Classes",
        kind = "cafebabe",
        format_item = function(x) return ("%s  %s  %s"):format(x.name, x.package, x.from) end,
      }, function(x) if x then open(x, uri) end end)
    end)
  end
  if query and query ~= "" then return ask(query) end
  vim.ui.input({ prompt = "Class: " }, ask)
end

return M
