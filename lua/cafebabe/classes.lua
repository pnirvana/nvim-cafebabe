--- Finds classes by name in the project, its dependencies and the JDK.
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

--- Whether library and JDK classes are searched too; kept for the session, like IntelliJ's "include non-project items".
M.libraries = false

local function title(list)
  if M.libraries then return "Classes (project + libraries)" end
  for _, x in ipairs(list or {}) do
    if x.project == false then return "Classes (libraries: nothing in the project)" end
  end
  return "Classes (project)"
end

local function from(x) return x.internal and x.from .. " · internal" or x.from end

local function open(item, uri)
  server.request("cafebabe/class", { class = item.class, uri = uri }, function(loc)
    if not loc then return ui.notify("No source or bytecode found for " .. item.class, vim.log.levels.WARN) end
    ui.open(vim.uri_to_fname(loc.uri), loc.range.start.line + 1, loc.range.start.character)
  end)
end

--- Live search in snacks.nvim's picker.
local function live(query, uri, client)
  Snacks.picker({
    title = title(),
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
          _, id = client:request("cafebabe/classes", { query = search, uri = uri, all = M.libraries }, function(_, r)
            result, done = r, true
            async:resume()
          end)
        end)
        async:on("abort", vim.schedule_wrap(function() if id and not done then client:cancel_request(id) end end))
        while not done do async:suspend() end
        local picker = ctx.picker
        if picker and picker.title ~= title(result) then
          picker.title = title(result)
          vim.schedule(function() if not picker.closed then picker:update_titles() end end)
        end
        for i, x in ipairs(result or {}) do cb({ text = x.class, idx = i, class = x.class, name = x.name, package = x.package, from = from(x) }) end
      end
    end,
    format = function(item)
      return { { item.name, "Type" }, { "  " }, { item.package, "Comment" }, { "  " }, { item.from, "CafebabeMuted", virtual = true } }
    end,
    actions = {
      cafebabe_libraries = function(picker)
        M.libraries = not M.libraries
        picker.title = title()
        picker:update_titles()
        picker:refresh()
      end,
    },
    win = { input = { keys = { ["<a-l>"] = { "cafebabe_libraries", mode = { "i", "n" }, desc = "Search libraries too" } } } },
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
  local ask
  function ask(q, all)
    if not q or q == "" then return end
    all = all or M.libraries
    server.request("cafebabe/classes", { query = q, uri = uri, all = all }, function(list)
      if not list or #list == 0 then return ui.notify("No class matches " .. q, vim.log.levels.WARN) end
      local more = not all and list[1].project ~= false
      if more then list[#list + 1] = { more = true } end
      vim.ui.select(list, {
        prompt = all and "Classes (project + libraries)" or title(list),
        kind = "cafebabe",
        format_item = function(x) return x.more and "Search libraries too…" or ("%s  %s  %s"):format(x.name, x.package, from(x)) end,
      }, function(x)
        if x and x.more then
          ask(q, true)
        elseif x then
          open(x, uri)
        end
      end)
    end)
  end
  if query and query ~= "" then return ask(query) end
  vim.ui.input({ prompt = "Class: " }, ask)
end

return M
