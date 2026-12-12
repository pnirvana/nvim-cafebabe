--- Maven tool window and goal runner.
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

local ns = vim.api.nvim_create_namespace("cafebabe.maven")
local PHASES = { "clean", "validate", "compile", "test", "package", "verify", "install", "deploy", "site" }
local state = { open = {}, skip_tests = false, jars = {} } -- jars: "g:a:v:c!dir" -> entries, or false while loading
local render

local function project(buf)
  local c = server.client(buf)
  return c and server.projects[c.config.root_dir]
end

local last

--- Runs goals in a terminal. opts: {module = "g:a", also_make = bool}
function M.run(goals, opts)
  opts = opts or {}
  local p = project()
  if not p then return ui.notify("No Maven project is loaded", vim.log.levels.WARN) end
  if not p.maven and not vim.uv.fs_stat(p.root .. "/pom.xml") then return ui.notify("This project has no pom.xml", vim.log.levels.WARN) end
  vim.cmd("silent! wall")
  last = { goals, opts }
  local cmd = vim.deepcopy(p.mvn)
  if opts.module and #p.modules > 1 then
    vim.list_extend(cmd, { "-pl", opts.module })
    if opts.also_make then cmd[#cmd + 1] = "-am" end
  end
  if state.skip_tests then cmd[#cmd + 1] = "-DskipTests" end
  vim.list_extend(cmd, goals)
  ui.terminal("maven", cmd, {
    cwd = p.root, title = "mvn " .. table.concat(goals, " "),
    env = type(p.mvnHome) == "string" and { JAVA_HOME = p.mvnHome } or nil,
    on_exit = function(code, out)
      local items = {}
      for _, l in ipairs(out) do
        l = l:gsub("\27%[[%d;]*m", ""):gsub("\r", "")
        local kind, f, ln, col, msg = l:match("%[(%u+)%]%s+(/.-):%[(%d+),(%d+)%]%s*(.*)")
        if f and (kind == "ERROR" or kind == "WARNING") then items[#items + 1] = { filename = f, lnum = tonumber(ln), col = tonumber(col), text = msg, type = kind:sub(1, 1) } end
      end
      if #items > 0 then vim.fn.setqflist({}, " ", { title = "mvn " .. table.concat(goals, " "), items = items }) end
      ui.notify("mvn " .. table.concat(goals, " ") .. (code == 0 and " finished" or " failed"), code == 0 and vim.log.levels.INFO or vim.log.levels.ERROR)
      server.request("cafebabe/rescan", vim.empty_dict())
    end,
  })
end

function M.last()
  if last then M.run(last[1], last[2]) else ui.notify("No Maven goal has run yet", vim.log.levels.WARN) end
end

function M.stop() return ui.stop_terminal("maven") end

-- ---------------------------------------------------------------- tool window

local function rows(p)
  local out = {}
  local function add(depth, id, kids, chunks, data)
    local open = state.open[id]
    local mark = kids and (open and "▾ " or "▸ ") or "  "
    table.insert(chunks, 1, { ("  "):rep(depth) .. mark, "CafebabeMuted" })
    out[#out + 1] = { chunks = chunks, id = id, kids = kids, data = data or {} }
    return kids and open
  end
  if p.error then out[#out + 1] = { chunks = { { "Import failed: " .. p.error:match("[^\n]*"), "CafebabeFailed" } }, data = {} } end
  out[#out + 1] = { chunks = { { "JDK " .. (p.jdk and p.jdk.version or "not found") .. (state.skip_tests and "   skipping tests" or ""), "CafebabeMuted" } }, data = {} }
  if #(p.profiles or {}) > 0 and add(0, "profiles", true, { { "Profiles", "CafebabeTitle" } }) then
    for _, f in ipairs(p.profiles) do
      local on = vim.tbl_contains(p.activeProfiles or {}, f)
      add(1, "profile:" .. f, false, { { on and "[x] " or "[ ] " }, { f } }, { profile = f, on = on })
    end
  end
  if state.open["root"] == nil then state.open["root"] = true end
  for i, m in ipairs(p.modules) do
    local id = m.id
    if i == 1 and state.open[id] == nil then state.open[id] = true end
    if add(0, id, true, { { m.name or m.artifactId, "CafebabeTitle" }, { "  " .. m.packaging, "CafebabeMuted" } }, { module = m }) then
      if state.open[id .. "/life"] == nil then state.open[id .. "/life"] = i == 1 end
      if add(1, id .. "/life", true, { { "Lifecycle" } }, { module = m }) then
        for _, g in ipairs(PHASES) do add(2, id .. "/life/" .. g, false, { { g } }, { module = m, goals = { g }, also_make = true }) end
      end
      if add(1, id .. "/plugins", true, { { "Plugins" } }, { module = m }) then
        for _, pl in ipairs(m.plugins or {}) do
          local pid = id .. "/plugins/" .. pl.artifactId
          local prefix = pl.artifactId:gsub("^maven%-", ""):gsub("%-maven%-plugin$", ""):gsub("%-plugin$", "")
          if add(2, pid, true, { { prefix }, { "  " .. (pl.version or ""), "CafebabeMuted" } }, { module = m }) then
            local seen = {}
            for _, e in ipairs(pl.executions or {}) do
              for _, g in ipairs(e.goals or {}) do
                if not seen[g] then
                  seen[g] = true
                  local coord = table.concat({ pl.groupId or "org.apache.maven.plugins", pl.artifactId, pl.version }, ":") .. ":" .. g
                  add(3, pid .. "/" .. g, false, { { prefix .. ":" .. g } }, { module = m, goals = { coord } })
                end
              end
            end
          end
        end
      end
      if add(1, id .. "/deps", true, { { "Dependencies" } }, { module = m }) then
        --- Content of a jar, one level at a time.
        local function jar(d, depth, path, dir)
          local entries = state.jars[M.jar_key(d, dir)]
          if not entries then
            add(depth, nil, false, { { entries == false and "loading…" or "no jar file", "CafebabeMuted" } })
            return
          end
          for _, e in ipairs(entries) do
            local eid = path .. "!" .. (e.dir or e.class or e.file)
            local hl = e.dir and "Directory" or e.class and "Type" or nil
            if add(depth, eid, e.dir ~= nil, { { e.name, hl } }, { module = m, dependency = d, jar = d, dir = e.dir, class = e.class, file = e.file }) then jar(d, depth + 1, path, e.dir) end
          end
        end
        local function deps(n, depth, path)
          for _, d in ipairs(n.children or {}) do
            local did = path .. "/" .. d.artifactId
            local kids = #(d.children or {}) > 0
            local own = vim.iter(p.modules):any(function(x) return x.id == (d.groupId or "") .. ":" .. d.artifactId end)
            if add(depth, did, kids or not own, { { d.artifactId }, { "  " .. (d.version or ""), "CafebabeMuted" }, { (d.scope or "compile") ~= "compile" and "  " .. d.scope or "", "CafebabeSkipped" } }, { module = m, dependency = d, leaf = not kids }) then
              deps(d, depth + 1, did)
              if not own and add(depth + 1, did .. "!", true, { { ("%s-%s.jar"):format(d.artifactId, d.version or ""), "CafebabeMuted" } }, { module = m, dependency = d, jar = d, dir = "" }) then
                jar(d, depth + 2, did, "")
              end
            end
          end
        end
        deps(type(m.tree) == "table" and (m.tree.children and m.tree or { children = m.tree }) or {}, 2, id .. "/deps")
      end
    end
  end
  return out
end

local current

function render()
  if not state.buf or not vim.api.nvim_buf_is_valid(state.buf) then return end
  current = project(state.source) or current
  if not current then return end
  state.rows = rows(current)
  ui.render(state.buf, ns, vim.tbl_map(function(r) return r.chunks end, state.rows))
end

function M.jar_key(d, dir) return table.concat({ d.groupId or "", d.artifactId, d.version or "", d.classifier or "" }, ":") .. "!" .. dir end

--- Loads a directory of a jar unless it is known.
local function load(d, dir)
  local key = M.jar_key(d, dir)
  if state.jars[key] ~= nil then return end
  state.jars[key] = false
  server.request("cafebabe/jar", { groupId = d.groupId, artifactId = d.artifactId, version = d.version, classifier = d.classifier, dir = dir }, function(r)
    state.jars[key] = r and r.entries or nil
    render()
  end, state.source)
end

local function unfold(r)
  local open = not state.open[r.id]
  state.open[r.id] = open
  if open and r.data.jar then load(r.data.jar, r.data.dir) end
  if open and r.data.leaf then -- nothing else to see there
    state.open[r.id .. "!"] = true
    load(r.data.dependency, "")
  end
  render()
end

--- Opens a class or text file of a jar.
local function open(d)
  local dep = d.jar
  if d.class then
    return server.request("cafebabe/class", { class = d.class, uri = vim.uri_from_fname(d.module.pom) }, function(loc)
      if not loc then return ui.notify("Cannot show " .. d.class, vim.log.levels.WARN) end
      ui.open(vim.uri_to_fname(loc.uri), loc.range.start.line + 1, loc.range.start.character)
    end, state.source)
  end
  server.request("cafebabe/jarFile", { groupId = dep.groupId, artifactId = dep.artifactId, version = dep.version, classifier = dep.classifier, file = d.file }, function(r)
    if not r then return ui.notify(d.file .. " is not a text file", vim.log.levels.WARN) end
    ui.open(r.path)
  end, state.source)
end

local function row()
  return state.rows and state.rows[vim.api.nvim_win_get_cursor(0)[1]]
end

local function activate()
  local r = row()
  if not r then return end
  if r.data.goals then
    vim.api.nvim_set_current_win(ui.code_window() or 0)
    return M.run(r.data.goals, { module = r.data.module.id, also_make = r.data.also_make })
  end
  if r.data.profile then
    local on = {}
    for _, p in ipairs(current.activeProfiles or {}) do if p ~= r.data.profile then on[#on + 1] = p end end
    on[#on + 1] = (r.data.on and "!" or "") .. r.data.profile
    return server.request("cafebabe/reload", { profiles = on })
  end
  if r.data.class or r.data.file then return open(r.data) end
  if r.kids then unfold(r) end
end

function M.toggle()
  local w = state.buf and vim.fn.win_findbuf(state.buf)[1]
  if w then return vim.api.nvim_win_close(w, true) end
  state.source = vim.api.nvim_get_current_buf()
  if not project() then return ui.notify("No Maven project is loaded yet", vim.log.levels.WARN) end
  if not state.buf or not vim.api.nvim_buf_is_valid(state.buf) then
    state.buf = ui.scratch("cafebabe-maven")
    ui.keymaps(state.buf, {
      { { "<cr>", "o" }, activate, "Run goal, toggle profile, unfold or open" },
      { { "<tab>", "za" }, function() local r = row() if r and r.kids then unfold(r) end end, "Fold or unfold" },
      { "p", function()
        local r = row()
        if not r or not r.data.module then return end
        ui.open(r.data.module.pom)
        if r.data.dependency then vim.fn.search("<artifactId>\\s*" .. r.data.dependency.artifactId, "cw") end
      end, "Open pom.xml" },
      { "t", function() state.skip_tests = not state.skip_tests render() end, "Toggle skipping tests" },
      { "e", function()
        local r = row()
        local goals = vim.fn.input("mvn ")
        if goals ~= "" then M.run(vim.split(goals, "%s+"), { module = r and r.data.module and r.data.module.id }) end
      end, "Run other goals on this module" },
      { "R", function() server.request("cafebabe/reload", vim.empty_dict()) end, "Reload the project" },
      { "q", "<cmd>close<cr>", "Close" },
    })
    vim.api.nvim_create_autocmd("User", { pattern = "CafebabeProject", callback = vim.schedule_wrap(function()
      state.jars = {} -- versions may have changed
      for _, r in ipairs(state.rows or {}) do if r.data.jar and state.open[r.id] and r.data.dir then load(r.data.jar, r.data.dir) end end
      render()
    end) })
  end
  vim.cmd("botright 45vsplit")
  vim.api.nvim_win_set_buf(0, state.buf)
  ui.window_options(0)
  vim.wo.winfixwidth = true
  render()
end

-- ---------------------------------------------------------------- Maven Central

--- Searches Maven Central and inserts the chosen dependency into the pom.
function M.add_dependency(query)
  local function search(q)
    if not q or q == "" then return end
    vim.system({ "curl", "-fsSL", "--max-time", "25", "-G", "https://central.sonatype.com/solrsearch/select", "--data-urlencode", "q=" .. q, "-d", "rows=40", "-d", "wt=json" }, { text = true }, vim.schedule_wrap(function(r)
      local ok, j = pcall(vim.json.decode, r.stdout or "")
      if r.code ~= 0 or not ok then return ui.notify("Maven Central did not answer", vim.log.levels.ERROR) end
      local docs = j.response.docs
      if #docs == 0 then return ui.notify("Nothing found for " .. q) end
      vim.ui.select(docs, { prompt = "Add dependency", format_item = function(d) return ("%s:%s  %s"):format(d.g, d.a, d.latestVersion or d.v) end }, function(d)
        if d then M.insert(d.g, d.a, d.latestVersion or d.v) end
      end)
    end))
  end
  if query then search(query) else vim.ui.input({ prompt = "Search Maven Central: " }, search) end
end

function M.insert(g, a, v)
  local p = project()
  if vim.fs.basename(vim.api.nvim_buf_get_name(0)) ~= "pom.xml" then
    local best
    for _, m in ipairs(p and p.modules or {}) do
      if vim.startswith(vim.api.nvim_buf_get_name(0), m.dir .. "/") and (not best or #m.dir > #best.dir) then best = m end
    end
    if not best then return ui.notify("No pom.xml for this file", vim.log.levels.WARN) end
    vim.cmd.edit(vim.fn.fnameescape(best.pom))
  end
  local lines = vim.api.nvim_buf_get_lines(0, 0, -1, false)
  -- The project's own <dependencies>, not those of plugins, profiles or dependencyManagement.
  local depth, at = {}, nil
  for i, l in ipairs(lines) do
    for close, tag, self in l:gmatch("<(/?)([%w.:-]+)[^<>]-(/?)>") do
      if close == "" and self == "" then depth[#depth + 1] = tag
      elseif close == "/" then
        if tag == "dependencies" and #depth == 2 then at = i end
        depth[#depth] = nil
      end
    end
  end
  local unit = "  "
  local dep = { "<dependency>", unit .. "<groupId>" .. g .. "</groupId>", unit .. "<artifactId>" .. a .. "</artifactId>", unit .. "<version>" .. v .. "</version>", "</dependency>" }
  local pad = unit:rep(2)
  if not at then
    for i = #lines, 1, -1 do if lines[i]:match("</project>") then at = i break end end
    if not at then return end
    table.insert(dep, 1, "<dependencies>")
    for i = 2, #dep do dep[i] = unit .. dep[i] end
    dep[#dep + 1] = "</dependencies>"
    pad = unit
  end
  for i, l in ipairs(dep) do dep[i] = pad .. l end
  vim.api.nvim_buf_set_lines(0, at - 1, at - 1, false, dep)
  vim.api.nvim_win_set_cursor(0, { at + 1, 0 })
  ui.notify("Added " .. a .. ". Save the pom to import it.")
end

return M
