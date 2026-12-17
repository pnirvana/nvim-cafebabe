--- cafebabe: Java, Groovy, Spock, Maven and Gradle support.
local M = {}

local function has_kind(kind) return function() vim.lsp.buf.code_action({ context = { only = { kind }, diagnostics = {} } }) end end

local function organize() vim.lsp.buf.code_action({ apply = true, context = { only = { "source.organizeImports" }, diagnostics = {} } }) end

-- name -> {function(args), completion?}
local function debug_(f) return function(o) f(vim.tbl_extend("force", o or {}, { debug = true })) end end
local T = setmetatable({}, { __index = function(_, k) return function(...) return require("cafebabe.test")[k](...) end end })
local B = setmetatable({}, { __index = function(_, k) return function(...) return require("cafebabe.build")[k](...) end end })
local V = setmetatable({}, { __index = function(_, k) return function(...) return require("cafebabe.maven")[k](...) end end })

local TESTS = { nearest = T.nearest, file = T.file, all = T.module, package = T.package, last = T.last, failed = T.failed }

local PHASES = { "clean", "validate", "compile", "test", "package", "verify", "install", "deploy", "dependency:tree", "dependency:analyze", "versions:display-dependency-updates" }

M.commands = {
  build = { function() B.build() end, "Compile the current module" },
  ["build-all"] = { function() B.build({ all = true }) end, "Compile every module" },
  rebuild = { function() B.build({ all = true, full = true }) end, "Compile everything from scratch" },
  run = { function(a) B.run({ args = a }) end, "Run a main class; arguments are passed on" },
  debug = { function(a) B.run({ args = a, debug = true }) end, "Debug a main class" },
  rerun = { function() B.run({ last = true }) end, "Run the last main class again" },
  hotswap = { function() B.hotswap() end, "Reload changed classes into the debugged program" },
  stop = { function()
    require("cafebabe.test").stop()
    for _, t in ipairs({ "run", "maven" }) do require("cafebabe.ui").stop_terminal(t) end
  end, "Stop running tests, program and Maven or Gradle" },
  test = { function(a) (TESTS[a[1] or "nearest"] or T.nearest)() end, "Run tests: nearest, file, package, all, last, failed", vim.tbl_keys(TESTS) },
  ["debug-test"] = { function(a) debug_(TESTS[a[1] or "nearest"] or T.nearest)() end, "Debug tests", vim.tbl_keys(TESTS) },
  tests = { function() T.toggle() end, "Toggle the test window" },
  debugger = { function() require("cafebabe.debugger").toggle() end, "Toggle the debugger window" },
  evaluate = { function(a) require("cafebabe.debugger").evaluate(table.concat(a or {}, " ")) end, "Evaluate an expression in the paused program" },
  ["watch-value"] = { function(a) require("cafebabe.debugger").watch(table.concat(a or {}, " ")) end, "Show an expression's value at every stop" },
  breakpoint = { function() require("cafebabe.breakpoints").edit() end, "Edit the breakpoint of this line: condition, hit count, log message" },
  breakpoints = { function() require("cafebabe.debugger").show("breakpoints", true) end, "List the breakpoints" },
  pause = { function() require("cafebabe.debugger").pause() end, "Pause the debugged program" },
  ["debug-keys"] = { function() require("cafebabe.debugger").letters() end, "Single-letter debug keys on or off while paused" },
  watch = { function() T.toggle_watch() end, "Run the last test on every save" },
  ["goto-test"] = { function() T.alternate() end, "Switch between class and test" },
  ["create-test"] = { function() T.create() end, "Create a test for this class" },
  maven = { function() V.toggle() end, "Toggle the Maven or Gradle window" },
  dependency = { function(a) V.find(a and a[1]) end, "Find a dependency of the project, also a transitive one" },
  mvn = { function(a) if #a == 0 then V.last() else V.run(a) end end, "Run Maven goals", PHASES },
  gradle = { function(a) if #a == 0 then V.last() else V.run(a) end end, "Run Gradle tasks", { "clean", "classes", "test", "check", "assemble", "build", "bootRun", "run", "dependencies" } },
  ["add-dependency"] = { function(a) V.add_dependency(a[1] and table.concat(a, " ")) end, "Search Maven Central and add a dependency" },
  endpoints = { function() require("cafebabe.spring").endpoints() end, "Pick a Spring HTTP endpoint" },
  beans = { function() require("cafebabe.spring").beans() end, "Pick a Spring bean" },
  reload = { function() require("cafebabe.server").request("cafebabe/reload", vim.empty_dict()) end, "Import the Maven or Gradle project again" },
  ["generate-sources"] = { function() require("cafebabe.server").request("cafebabe/generateSources", vim.empty_dict()) end, "Run the code generators of the pom or build script" },
  ["call-hierarchy"] = { function() require("cafebabe.hierarchy").calls() end, "Show who calls this method and what it calls, as a tree" },
  ["type-hierarchy"] = { function() require("cafebabe.hierarchy").types() end, "Show the subtypes and supertypes of this class, as a tree" },
  class = { function(a) require("cafebabe.classes").find(a and a[1]) end, "Find a class, also in dependencies and the JDK" },
  ["download-sources"] = { function() require("cafebabe.library").download() end, "Download the sources of the library in this buffer" },
  ["organize-imports"] = { organize, "Organize imports" },
  ["copy-reference"] = { function()
    local p = vim.lsp.util.make_position_params(0, "utf-16")
    p.uri = p.textDocument.uri
    require("cafebabe.server").request("cafebabe/fqn", p, function(r) if r then vim.fn.setreg("+", r) require("cafebabe.ui").notify("Copied " .. r) end end)
  end, "Copy the qualified name under the cursor" },
  status = { function() require("cafebabe.status").show() end, "Show what the server is doing" },
  restart = { function() require("cafebabe.server").restart() end, "Restart the server" },
  log = { function() vim.cmd.tabedit(require("cafebabe.server").log) end, "Open the server log" },
}

-- lhs suffix, mode, action, description
local function keymaps(buf)
  local function map(lhs, rhs, desc, mode) vim.keymap.set(mode or "n", lhs, rhs, { buffer = buf, silent = true, desc = desc }) end
  map("<leader>tr", function() T.nearest() end, "Run Nearest")
  map("<leader>tt", function() T.file() end, "Run File")
  map("<leader>tT", function() T.module() end, "Run All in Module")
  map("<leader>tp", function() T.package() end, "Run Package")
  map("<leader>tl", function() T.last() end, "Run Last")
  map("<leader>tf", function() T.failed() end, "Run Failed")
  map("<leader>td", function() T.nearest({ debug = true }) end, "Debug Nearest")
  map("<leader>ts", function() T.toggle() end, "Toggle Test Window")
  map("<leader>to", function() T.output() end, "Show Output")
  map("<leader>tS", function() T.stop() end, "Stop")
  map("<leader>tw", function() T.toggle_watch() end, "Toggle Watch")

  map("<leader>jb", M.commands.build[1], "Build Module")
  map("<leader>jB", M.commands.rebuild[1], "Rebuild All")
  map("<leader>jr", function() B.run() end, "Run Main Class")
  map("<leader>jd", function() B.run({ debug = true }) end, "Debug Main Class")
  map("<leader>jl", function() B.run({ last = true }) end, "Run Last")
  map("<leader>js", M.commands.stop[1], "Stop")
  map("<leader>jh", function() B.hotswap() end, "Hot Swap Classes")
  map("<leader>jt", function() T.alternate() end, "Go to Test or Class")
  map("<leader>jT", function() T.create() end, "Create Test")
  map("<leader>jo", organize, "Organize Imports")
  map("<leader>jg", has_kind("source.generate"), "Generate Code")
  map("<leader>ji", has_kind("source.implement"), "Implement Methods")
  map("<leader>jm", function() V.toggle() end, "Maven/Gradle Window")
  map("<leader>jD", function() V.find() end, "Find Dependency")
  map("<leader>je", M.commands.endpoints[1], "Spring Endpoints")
  map("<leader>jf", M.commands.class[1], "Find Class")
  map("<leader>jc", M.commands["call-hierarchy"][1], "Call Hierarchy")
  map("<leader>jC", M.commands["type-hierarchy"][1], "Class Hierarchy")
  map("<leader>jn", M.commands.beans[1], "Spring Beans")
  if require("cafebabe.config").debug.ui then -- LazyVim's keys for nvim-dap-ui, which sits these sessions out
    map("<leader>du", M.commands.debugger[1], "Debugger Window")
    map("<leader>de", function() require("cafebabe.debugger").evaluate_here() end, "Evaluate", { "n", "x" })
    map("<leader>db", function() require("cafebabe.breakpoints").toggle() end, "Toggle Breakpoint")
    map("<leader>dB", M.commands.breakpoint[1], "Edit Breakpoint")
    map("<leader>dL", M.commands.breakpoints[1], "List Breakpoints")
    map("<leader>dP", M.commands.pause[1], "Pause")
  end
  map("<leader>jy", M.commands["copy-reference"][1], "Copy Reference")
  map("<leader>jG", M.commands["generate-sources"][1], "Generate Sources")
  map("<leader>jR", M.commands.reload[1], "Reload Project")
  map("<leader>jx", has_kind("refactor"), "Refactor", { "n", "x" })
  for key, what in pairs({ v = "variable", c = "constant", m = "method" }) do
    map("<leader>j" .. key, function()
      vim.lsp.buf.code_action({ apply = true, context = { only = { "refactor.extract" }, diagnostics = {} }, filter = function(a) return a.title == "Extract " .. what end })
    end, "Extract " .. what:gsub("^%l", string.upper), "x")
  end
  pcall(function() require("which-key").add({ { "<leader>j", group = "java", buffer = buf, mode = { "n", "x" } }, { "<leader>t", group = "test", buffer = buf } }) end)
end

--- Package and type for a new source file.
local function template(buf)
  local path = vim.api.nvim_buf_get_name(buf)
  if vim.api.nvim_buf_line_count(buf) > 1 or vim.api.nvim_buf_get_lines(buf, 0, 1, false)[1] ~= "" then return end
  local dir, name, ext = path:match("/src/%w+/%w+/(.-)/?([^/]+)%.(%w+)$")
  if not name or name:match("%-") then return end
  local lines = {}
  local java = ext == "java"
  if dir ~= "" then vim.list_extend(lines, { "package " .. dir:gsub("/", ".") .. (java and ";" or ""), "" }) end
  if name == "package-info" then return end
  local spec = not java and (name:match("Spec$") or name:match("Specification$"))
  if spec then vim.list_extend(lines, { "import spock.lang.Specification", "" }) end
  vim.list_extend(lines, { (java and "public " or "") .. "class " .. name .. (spec and " extends Specification" or "") .. " {", "", "}" })
  vim.api.nvim_buf_set_lines(buf, 0, -1, false, lines)
  if vim.api.nvim_get_current_buf() == buf then vim.api.nvim_win_set_cursor(0, { #lines - 1, 0 }) end
end

function M.setup(opts)
  if vim.fn.has("nvim-0.11") == 0 then return vim.notify("cafebabe needs Neovim 0.11 or newer", vim.log.levels.ERROR) end
  local config = require("cafebabe.config")
  local server = require("cafebabe.server")
  config.setup(opts)
  local ui = require("cafebabe.ui")
  ui.highlights()
  local group = vim.api.nvim_create_augroup("cafebabe", { clear = true })
  local function on(event, o) o.group = group vim.api.nvim_create_autocmd(event, o) end

  on("ColorScheme", { callback = ui.highlights })
  on({ "BufReadPost" }, { pattern = server.cache .. "/library/*", callback = function(e) vim.bo[e.buf].readonly = true vim.bo[e.buf].modifiable = false end })
  on("BufEnter", { pattern = { "*.java", "*.groovy" }, callback = function(e) require("cafebabe.library").entered(e.buf) end })
  if config.templates then on("BufNewFile", { pattern = { "*.java", "*.groovy" }, callback = function(e) template(e.buf) end }) end
  on("LspAttach", {
    callback = function(e)
      local c = vim.lsp.get_client_by_id(e.data.client_id)
      if not c then return end
      local ft = vim.bo[e.buf].filetype
      if (c.name == "jdtls" or c.name == "groovyls") and #vim.lsp.get_clients({ name = "cafebabe", bufnr = e.buf }) > 0 then
        vim.notify_once(c.name .. " is attached next to cafebabe, so everything shows up twice. Disable it (e.g. the nvim-java plugin).", vim.log.levels.WARN)
      end
      if c.name ~= "cafebabe" or ft ~= "java" and ft ~= "groovy" then return end
      if e.buf == vim.api.nvim_get_current_buf() then require("cafebabe.library").entered(e.buf) end
      if config.keymaps then keymaps(e.buf) end
      if ft == "groovy" and config.format.groovy.indent_size then vim.bo[e.buf].shiftwidth = config.format.groovy.indent_size end
      if ft == "groovy" and config.format.groovy.indent_labels then require("cafebabe.indent").attach(e.buf) end
      require("cafebabe.test").refresh_signs(e.buf)
    end,
  })
  local timer = assert(vim.uv.new_timer())
  on({ "TextChanged", "InsertLeave", "BufWritePost" }, {
    pattern = { "*.java", "*.groovy" },
    callback = function(e)
      timer:stop()
      timer:start(500, 0, vim.schedule_wrap(function() if vim.api.nvim_buf_is_valid(e.buf) then require("cafebabe.test").refresh_signs(e.buf) end end))
    end,
  })
  on("BufWritePost", {
    pattern = { "*.java", "*.groovy" },
    callback = function()
      if config.build.on_save then
        local dap = package.loaded.dap
        if dap and dap.session() then B.hotswap(true) else B.build({ quiet = true }) end
      end
      require("cafebabe.test").saved()
    end,
  })
  -- Gradle build scripts have no client of their own: tell the server they changed.
  on("BufWritePost", {
    pattern = { "*.gradle", "*.gradle.kts", "gradle.properties", "libs.versions.toml" },
    callback = function()
      for _, c in ipairs(vim.lsp.get_clients({ name = "cafebabe" })) do c:notify("cafebabe/rescan", vim.empty_dict()) end
    end,
  })
  -- Files may have changed outside the editor: git, code generators, another terminal.
  on({ "FocusGained", "TermLeave" }, { callback = function()
    for _, c in ipairs(vim.lsp.get_clients({ name = "cafebabe" })) do c:notify("cafebabe/rescan", vim.empty_dict()) end
  end })

  vim.api.nvim_create_user_command("Cafebabe", function(a)
    local name = a.fargs[1]
    local c = M.commands[name]
    if not c then return ui.notify("Unknown command: " .. tostring(name), vim.log.levels.ERROR) end
    c[1](vim.list_slice(a.fargs, 2))
  end, {
    nargs = "+", desc = "Java, Groovy, Spock, Maven and Gradle tools",
    complete = function(lead, line)
      local sub = line:match("^%s*%S+%s+(%S+)%s")
      local items = sub and (M.commands[sub] or {})[3] or not sub and vim.tbl_keys(M.commands) or {}
      items = vim.tbl_filter(function(i) return vim.startswith(i, lead) end, items)
      table.sort(items)
      return items
    end,
  })

  if package.loaded.dap then
    require("cafebabe.dap").setup()
  else -- lazy.nvim announces it once something needs it
    on("User", { pattern = "LazyLoad", callback = function(e) if e.data == "nvim-dap" then vim.schedule(function() require("cafebabe.dap").setup() end) end end })
  end
  require("cafebabe.status").setup(group)
  server.enable()
end

--- Server state for a statusline, e.g. "✓ cafebabe"; empty in unrelated buffers.
function M.status() return require("cafebabe.status").text() end

--- For nvim-dap specs: adds the adapter and configurations to an already loaded nvim-dap.
function M.dap() return require("cafebabe.dap").setup() end

return M
