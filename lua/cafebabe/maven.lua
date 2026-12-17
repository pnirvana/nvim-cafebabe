--- Maven and Gradle tool window, goal and task runner.
local server = require("cafebabe.server")
local ui = require("cafebabe.ui")

local M = {}

local ns = vim.api.nvim_create_namespace("cafebabe.maven")
local PHASES = { "clean", "validate", "compile", "test", "package", "verify", "install", "deploy", "site" }
--- Tasks shown for each Gradle project, when it has them.
local TASKS = { "clean", "classes", "test", "check", "assemble", "build", "jar", "run", "bootRun", "bootJar", "publishToMavenLocal", "dependencies" }

local function gradle(p) return p and p.tool == "gradle" end
local function tool(p) return gradle(p) and "gradle" or "mvn" end
local state = { open = {}, skip_tests = false, jars = {} } -- jars: "g:a:v:c!dir" -> entries, or false while loading
local render

local function project(buf)
  local c = server.client(buf)
  return c and server.projects[c.config.root_dir]
end

local last

--- Problems in the output of javac, Groovy, Kotlin and Maven.
local function problem(l)
  local kind, f, ln, col, msg = l:match("%[(%u+)%]%s+(/.-):%[(%d+),(%d+)%]%s*(.*)")
  if f and (kind == "ERROR" or kind == "WARNING") then return { filename = f, lnum = tonumber(ln), col = tonumber(col), text = msg, type = kind:sub(1, 1) } end
  f, ln, kind, msg = l:match("^(/.-%.%a+):(%d+): (%a+): (.*)") -- javac
  if f and (kind == "error" or kind == "warning") then return { filename = f, lnum = tonumber(ln), text = msg, type = kind:sub(1, 1):upper() } end
  kind, f, ln, col, msg = l:match("^([ew]): file://(/.-):(%d+):(%d+) (.*)") -- Kotlin
  if f then return { filename = f, lnum = tonumber(ln), col = tonumber(col), text = msg, type = kind:upper() } end
  f, ln, msg = l:match("^(/.-%.groovy): (%d+): (.*)") -- Groovy
  if f then return { filename = f, lnum = tonumber(ln), text = msg, type = "E" } end
end

--- Runs Maven goals or Gradle tasks in a terminal. opts: {module = "g:a", also_make = bool}
function M.run(goals, opts)
  opts = opts or {}
  local p = project()
  if not p then return ui.notify("No Maven or Gradle project is loaded", vim.log.levels.WARN) end
  if not p.maven and not gradle(p) and not vim.uv.fs_stat(p.root .. "/pom.xml") then return ui.notify("This project has no Maven or Gradle build", vim.log.levels.WARN) end
  vim.cmd("silent! wall")
  last = { goals, opts }
  local cmd = vim.deepcopy(p.mvn)
  local mod = opts.module and vim.iter(p.modules):find(function(m) return m.id == opts.module end)
  if gradle(p) then
    -- Tasks of the root project run in every project, as on the command line.
    local prefix = mod and type(mod.path) == "string" and mod.path ~= ":" and mod.path .. ":" or ""
    cmd[#cmd + 1] = "--console=plain"
    if state.skip_tests then vim.list_extend(cmd, { "-x", "test" }) end
    for _, g in ipairs(goals) do cmd[#cmd + 1] = (g:sub(1, 1) == "-" or g:find(":", 1, true)) and g or prefix .. g end
  else
    if opts.module and #p.modules > 1 then
      vim.list_extend(cmd, { "-pl", opts.module })
      if opts.also_make then cmd[#cmd + 1] = "-am" end
    end
    if state.skip_tests then cmd[#cmd + 1] = "-DskipTests" end
    vim.list_extend(cmd, goals)
  end
  local title = tool(p) .. " " .. table.concat(goals, " ")
  ui.terminal("maven", cmd, {
    cwd = p.root, title = title,
    env = type(p.mvnHome) == "string" and { JAVA_HOME = p.mvnHome } or nil,
    on_exit = function(code, out)
      local items = {}
      for _, l in ipairs(out) do
        items[#items + 1] = problem((l:gsub("\27%[[%d;]*m", ""):gsub("\r", "")))
      end
      if #items > 0 then vim.fn.setqflist({}, " ", { title = title, items = items }) end
      ui.notify(title .. (code == 0 and " finished" or " failed"), code == 0 and vim.log.levels.INFO or vim.log.levels.ERROR)
      server.request("cafebabe/rescan", vim.empty_dict())
    end,
  })
end

function M.last()
  if last then M.run(last[1], last[2]) else ui.notify("No Maven goal or Gradle task has run yet", vim.log.levels.WARN) end
end

function M.stop() return ui.stop_terminal("maven") end

-- ---------------------------------------------------------------- tool window

local function tree(m) return type(m.tree) == "table" and (m.tree.children or m.tree) or {} end

local function coordinate(d) return table.concat({ d.groupId or "", d.artifactId, d.type or "", d.classifier or "" }, ":") end

local function node_id(path, d) return path .. "/" .. coordinate(d) end

--- Where each artifact of a module is really taken from, by coordinate.
local function winners(m)
  local out = {}
  local function walk(list)
    for _, d in ipairs(list) do
      if not d.omitted then out[coordinate(d)] = d end
      walk(d.children or {})
    end
  end
  walk(tree(m))
  return out
end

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
    local kind = gradle(p) and (m.packaging == "pom" and (m.path == ":" and "root" or "") or "java") or m.packaging
    if add(0, id, true, { { m.name or m.artifactId, "CafebabeTitle" }, { "  " .. kind, "CafebabeMuted" } }, { module = m }) then
      if state.open[id .. "/life"] == nil then state.open[id .. "/life"] = i == 1 end
      if gradle(p) then
        if add(1, id .. "/life", true, { { "Tasks" } }, { module = m }) then
          local has = {}
          for _, t in ipairs(type(m.tasks) == "table" and m.tasks or {}) do has[t] = true end
          for _, t in ipairs(TASKS) do
            -- The root's own list is short, but every project's tasks run from there.
            if has[t] or m.path == ":" and vim.tbl_contains({ "clean", "test", "check", "assemble", "build" }, t) then
              add(2, id .. "/life/" .. t, false, { { t } }, { module = m, goals = { t } })
            end
          end
        end
      elseif add(1, id .. "/life", true, { { "Lifecycle" } }, { module = m }) then
        for _, g in ipairs(PHASES) do add(2, id .. "/life/" .. g, false, { { g } }, { module = m, goals = { g }, also_make = true }) end
      end
      if not gradle(p) and add(1, id .. "/plugins", true, { { "Plugins" } }, { module = m }) then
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
      if m.packaging ~= "pom" and add(1, id .. "/deps", true, { { "Dependencies" } }, { module = m }) then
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
        local index = winners(m)
        local function deps(list, depth, path, top)
          for _, d in ipairs(list) do
            local did = node_id(path, d)
            -- Asked for here too, but Maven takes it from another place, maybe in another version.
            local used = d.omitted and index[coordinate(d)] or d
            local children = used.children or {}
            local own = vim.iter(p.modules):any(function(x) return x.id == (d.groupId or "") .. ":" .. d.artifactId end)
            local version = d.version or ""
            if d.omitted and d.omitted ~= d.version then version = version .. " → " .. d.omitted end
            local data = { module = m, dependency = used, top = top or d, leaf = #children == 0 }
            if add(depth, did, #children > 0 or not own, { { d.artifactId, d.omitted and "CafebabeMuted" or nil }, { "  " .. version, "CafebabeMuted" }, { (d.scope or "compile") ~= "compile" and "  " .. d.scope or "", "CafebabeSkipped" } }, data) then
              deps(children, depth + 1, did, top or d)
              if not own and add(depth + 1, did .. "!", true, { { ("%s-%s.jar"):format(used.artifactId, used.version or ""), "CafebabeMuted" } }, { module = m, dependency = used, top = top or d, jar = used, dir = "" }) then
                jar(used, depth + 2, did, "")
              end
            end
          end
        end
        deps(tree(m), 2, id .. "/deps")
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

--- Every place in every module's dependency tree, unfolded or not. Each has the ids of the nodes above it.
local function places(p)
  local out = {}
  for _, m in ipairs(p.modules) do
    local function walk(list, path, above, via)
      for _, d in ipairs(list) do
        local id = node_id(path, d)
        out[#out + 1] = { id = id, above = above, via = via, module = m, dependency = d, coordinate = coordinate(d) }
        if d.children then walk(d.children, id, vim.list_extend({ id }, above), vim.list_extend(vim.list_slice(via), { d.artifactId })) end
      end
    end
    walk(tree(m), m.id .. "/deps", { m.id, m.id .. "/deps" }, {})
  end
  return out
end

--- Unfolds the tree down to a place and puts the cursor there.
local function reveal(place)
  for _, id in ipairs(place.above) do state.open[id] = true end
  render()
  local w = vim.fn.win_findbuf(state.buf)[1]
  for i, r in ipairs(state.rows) do
    if w and r.id == place.id then
      vim.api.nvim_set_current_win(w)
      vim.api.nvim_win_set_cursor(w, { i, 0 })
      vim.cmd("normal! zz")
      return
    end
  end
end

--- Goes to the next (1) or previous (-1) place that asks for the dependency searched last.
local function again(step)
  local same = vim.tbl_filter(function(x) return x.coordinate == state.found.coordinate end, places(current))
  local at = 1
  for i, x in ipairs(same) do if x.id == state.found.id then at = i end end
  local next_ = same[(at - 1 + step) % math.max(#same, 1) + 1]
  if not next_ then return end
  state.found = next_
  reveal(next_)
  vim.api.nvim_echo({ { ("%s  %d of %d places"):format(next_.dependency.artifactId, (at - 1 + step) % #same + 1, #same) } }, false, {})
end

--- Searches the dependencies of all modules, transitive ones included, and shows the chosen one in the tree.
---@param query? string
function M.find(query)
  if not (state.buf and vim.fn.win_findbuf(state.buf)[1]) then M.toggle() end
  if not (state.buf and vim.fn.win_findbuf(state.buf)[1]) then return end
  local items, count = {}, {}
  for _, x in ipairs(places(current)) do
    local key = x.module.id .. " " .. x.coordinate
    count[key] = (count[key] or 0) + 1
    if not x.dependency.omitted then
      x.key = key
      x.text = ("%s:%s %s"):format(x.dependency.groupId or "", x.dependency.artifactId, x.dependency.version or "")
      items[#items + 1] = x
    end
  end
  if #items == 0 then return ui.notify("No dependencies", vim.log.levels.WARN) end
  local function detail(x)
    local from = #x.via > 0 and "via " .. table.concat(x.via, " › ") or "direct"
    if count[x.key] > 1 then from = from .. ("  +%d"):format(count[x.key] - 1) end
    return (#current.modules > 1 and x.module.artifactId .. "  " or "") .. from
  end
  local function choose(x)
    if not x then return end
    state.found = x
    reveal(x)
    if count[x.key] > 1 then vim.api.nvim_echo({ { "n and N go to the other places that need " .. x.dependency.artifactId } }, false, {}) end
  end
  if _G.Snacks and Snacks.config and Snacks.config.picker and Snacks.config.picker.enabled ~= false then
    for i, x in ipairs(items) do x.idx = i end
    return Snacks.picker({
      title = "Dependencies",
      items = items,
      pattern = query,
      layout = { preset = "select" },
      format = function(x)
        return { { x.dependency.artifactId, "Type" }, { "  " .. (x.dependency.version or "") }, { "  " .. (x.dependency.groupId or ""), "Comment" }, { "  " .. detail(x), "CafebabeMuted" } }
      end,
      confirm = function(picker, x)
        picker:close()
        vim.schedule(function() choose(x) end)
      end,
    })
  end
  local function ask(q)
    if not q or q == "" then return end
    local hits = vim.tbl_filter(function(x) return x.text:lower():find(q:lower(), 1, true) end, items)
    if #hits == 0 then return ui.notify("No dependency matches " .. q, vim.log.levels.WARN) end
    if #hits == 1 then return choose(hits[1]) end
    vim.ui.select(hits, { prompt = "Dependencies", kind = "cafebabe", format_item = function(x) return x.text .. "  " .. detail(x) end }, choose)
  end
  if query and query ~= "" then return ask(query) end
  vim.ui.input({ prompt = "Dependency: " }, ask)
end

function M.toggle()
  local w = state.buf and vim.fn.win_findbuf(state.buf)[1]
  if w then return vim.api.nvim_win_close(w, true) end
  state.source = vim.api.nvim_get_current_buf()
  if not project() then return ui.notify("No Maven or Gradle project is loaded yet", vim.log.levels.WARN) end
  if project().tool == "plain" then return ui.notify("This project has no Maven or Gradle build", vim.log.levels.WARN) end
  if not state.buf or not vim.api.nvim_buf_is_valid(state.buf) then
    state.buf = ui.scratch("cafebabe-maven")
    ui.keymaps(state.buf, {
      { { "<cr>", "o" }, activate, "Run goal, toggle profile, unfold or open" },
      { { "<tab>", "za" }, function() local r = row() if r and r.kids then unfold(r) end end, "Fold or unfold" },
      { "/", function() M.find() end, "Search all dependencies, also folded ones" },
      { "?", function()
        state.found = nil -- n and N belong to this search now
        vim.api.nvim_feedkeys("?", "n", false)
      end, "Search the visible lines" },
      { "n", function() if state.found then again(1) else pcall(vim.cmd, "normal! n") end end, "Next place that needs the dependency found" },
      { "N", function() if state.found then again(-1) else pcall(vim.cmd, "normal! N") end end, "Previous place" },
      { "p", function()
        local r = row()
        if not r or not r.data.module then return end
        ui.open(r.data.module.pom)
        if r.data.dependency then vim.fn.search("<artifactId>\\s*" .. (r.data.top or r.data.dependency).artifactId, "cw") end
      end, "Open the pom.xml or build script" },
      { "t", function() state.skip_tests = not state.skip_tests render() end, "Toggle skipping tests" },
      { "e", function()
        local r = row()
        local goals = vim.fn.input(tool(current) .. " ")
        if goals ~= "" then M.run(vim.split(goals, "%s+"), { module = r and r.data.module and r.data.module.id }) end
      end, "Run other goals or tasks on this module" },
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

--- Adds the dependency to the top-level dependencies block of a Gradle build script.
local function insert_gradle(g, a, v)
  local file = vim.api.nvim_buf_get_name(0)
  local kts = file:match("%.kts$") ~= nil
  local line = kts and ('implementation("%s:%s:%s")'):format(g, a, v) or ("implementation '%s:%s:%s'"):format(g, a, v)
  local lines = vim.api.nvim_buf_get_lines(0, 0, -1, false)
  local at
  for i, l in ipairs(lines) do if l:match("^dependencies%s*{") then at = i end end
  if at then
    local indent = (lines[at + 1] or ""):match("^(%s+)%S") or "    "
    vim.api.nvim_buf_set_lines(0, at, at, false, { indent .. line })
    vim.api.nvim_win_set_cursor(0, { at + 1, #indent })
  else
    vim.api.nvim_buf_set_lines(0, -1, -1, false, { "", "dependencies {", "    " .. line, "}" })
    vim.api.nvim_win_set_cursor(0, { vim.api.nvim_buf_line_count(0) - 1, 4 })
  end
  ui.notify("Added " .. a .. ". Save the build script to import it.")
end

function M.insert(g, a, v)
  local p = project()
  local name = vim.fs.basename(vim.api.nvim_buf_get_name(0))
  if name ~= "pom.xml" and not (gradle(p) and name:match("^build%.gradle")) then
    local best
    for _, m in ipairs(p and p.modules or {}) do
      if vim.startswith(vim.api.nvim_buf_get_name(0), m.dir .. "/") and (not best or #m.dir > #best.dir) then best = m end
    end
    if not best then return ui.notify(gradle(p) and "No build script for this file" or "No pom.xml for this file", vim.log.levels.WARN) end
    vim.cmd.edit(vim.fn.fnameescape(best.pom))
  end
  if gradle(p) then return insert_gradle(g, a, v) end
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
