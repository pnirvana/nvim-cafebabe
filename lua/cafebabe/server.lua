--- Finds a JDK, builds the JVM side and starts the language server.
local config = require("cafebabe.config")

local M = {}

M.dir = vim.fs.dirname(vim.fs.dirname(vim.fs.dirname(vim.fs.normalize(debug.getinfo(1, "S").source:sub(2)))))
M.dist = M.dir .. "/dist"
M.cache = vim.fn.stdpath("cache") .. "/cafebabe"
M.log = M.cache .. "/server.log"
M.current = nil ---@type string? root of the project whose file was used last
M.projects = {} ---@type table<string, table> root -> last cafebabe/project payload

--- Major version of the JDK at `home`, or nil.
function M.jdk_version(home)
  local f = io.open(home .. "/release")
  if not f then return nil end
  local v = f:read("*a"):match('JAVA_VERSION="([%d%.]+)')
  f:close()
  if not v or vim.fn.executable(home .. "/bin/javac") == 0 then return nil end
  return tonumber(v:match("^1%.(%d+)") or v:match("^(%d+)"))
end

--- Installed JDKs, oldest first.
function M.jdks()
  local homes, seen = {}, {}
  local function add(h)
    h = h and vim.uv.fs_realpath(h)
    if not h or seen[h] then return end
    seen[h] = true
    local v = M.jdk_version(h)
    if v then homes[#homes + 1] = { home = h, version = v } end
  end
  add(vim.env.JAVA_HOME)
  local home = vim.env.HOME or ""
  for _, p in ipairs({
    "/Library/Java/JavaVirtualMachines/*/Contents/Home",
    home .. "/Library/Java/JavaVirtualMachines/*/Contents/Home",
    "/opt/homebrew/opt/openjdk*/libexec/openjdk.jdk/Contents/Home",
    "/usr/local/opt/openjdk*/libexec/openjdk.jdk/Contents/Home",
    "/usr/lib/jvm/*",
    home .. "/.sdkman/candidates/java/*",
    home .. "/.local/share/mise/installs/java/*",
    home .. "/.asdf/installs/java/*",
    home .. "/.jdks/*",
  }) do
    for _, d in ipairs(vim.fn.glob(p, true, true)) do add(d) end
  end
  table.sort(homes, function(a, b) return a.version < b.version end)
  return homes
end

--- JDK for the server process: the configured one, else the oldest that is new enough.
function M.java_home()
  if config.server.java_home then return vim.fs.normalize(config.server.java_home) end
  for _, j in ipairs(M.jdks()) do
    if j.version >= 21 then return j.home end
  end
end

--- Compiles the JVM side with Maven. Blocks; meant for lazy.nvim's build step.
function M.build()
  local home = M.java_home()
  if not home then return false, "cafebabe needs a JDK 21 or newer to run its server" end
  -- The bundled wrapper downloads Maven where there is none.
  local mvn = vim.fn.exepath("mvn")
  if mvn == "" then mvn = M.dir .. (vim.fn.has("win32") == 1 and "/jvm/mvnw.cmd" or "/jvm/mvnw") end
  local r = vim.system({ mvn, "-B", "-q", "-Dmaven.test.skip=true", "package" }, { cwd = M.dir .. "/jvm", env = { JAVA_HOME = home }, text = true }):wait()
  if r.code ~= 0 then return false, "cafebabe: building the server failed\n" .. (r.stdout or "") .. (r.stderr or "") end
  return true
end

function M.built() return vim.uv.fs_stat(M.dist .. "/server.jar") ~= nil end

function M.command()
  local home = M.java_home()
  if not home then error("no JDK 21 or newer found; set server.java_home") end
  local cmd = { home .. "/bin/java" }
  for p in ("api code comp file jvm main model parser processing tree util"):gmatch("%S+") do
    vim.list_extend(cmd, { "--add-opens", "jdk.compiler/com.sun.tools.javac." .. p .. "=ALL-UNNAMED" })
  end
  vim.list_extend(cmd, config.server.jvm_args)
  vim.fn.mkdir(M.cache, "p")
  return vim.list_extend(cmd, {
    "-Xss8m", "-XX:+UseSerialGC", "-XX:+UseStringDeduplication",
    "-Dcafebabe.dist=" .. M.dist, "-Dcafebabe.log=" .. M.log,
    "-cp", M.dist .. "/server.jar" .. (vim.fn.has("win32") == 1 and ";" or ":") .. M.dist .. "/lib/*", "cafebabe.Main",
  })
end

local GRADLE = { "settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts" }

--- Root of the Gradle build containing `dir`: the nearest folder with a settings file, else the topmost one with a
--- build file, within the repository.
local function gradle_root(dir)
  local top
  for d in vim.iter({ { dir }, vim.iter(vim.fs.parents(dir .. "/x")):totable() }):flatten() do
    if vim.uv.fs_stat(d .. "/settings.gradle") or vim.uv.fs_stat(d .. "/settings.gradle.kts") then return d end
    if vim.uv.fs_stat(d .. "/build.gradle") or vim.uv.fs_stat(d .. "/build.gradle.kts") then top = d end
    if vim.uv.fs_stat(d .. "/.git") then break end
  end
  return top
end

--- Whether a file belongs to the build setup of a Gradle build rather than to its code.
function M.is_gradle_file(path)
  local name = vim.fs.basename(path)
  return name:match("%.gradle$") ~= nil or name:match("%.gradle%.kts$") ~= nil or name == "gradle.properties" or name == "libs.versions.toml"
end

--- Root of a project without a build tool: the nearest folder with Eclipse or IntelliJ project files, else the folder
--- above the file's source folder, which follows from its package.
local function plain_root(path, dir)
  for d in vim.iter({ { dir }, vim.iter(vim.fs.parents(dir .. "/x")):totable() }):flatten() do
    if vim.uv.fs_stat(d .. "/.classpath") or vim.uv.fs_stat(d .. "/.idea") or #vim.fn.glob(vim.fn.fnameescape(d) .. "/*.iml", true, true) > 0 then return d end
    if vim.uv.fs_stat(d .. "/.git") then break end
  end
  local lines = vim.fn.filereadable(path) == 1 and vim.fn.readfile(path, "", 60) or {}
  local buf = vim.fn.bufnr(path)
  if buf > 0 and vim.api.nvim_buf_is_loaded(buf) then lines = vim.api.nvim_buf_get_lines(buf, 0, 60, false) end
  local pkg
  for _, l in ipairs(lines) do
    pkg = l:match("^%s*package%s+([%w_.]+)")
    if pkg then break end
  end
  local src = dir
  if pkg then
    local parts = vim.split(pkg, ".", { plain = true })
    for i = #parts, 1, -1 do
      if vim.fs.basename(src) ~= parts[i] then return nil end -- not where the package says
      src = vim.fs.dirname(src)
    end
  end
  local name, up = vim.fs.basename(src), vim.fs.dirname(src)
  -- src/main/java, src/test/groovy
  if (name == "java" or name == "groovy") and vim.fs.basename(vim.fs.dirname(up)) == "src" then return vim.fs.dirname(vim.fs.dirname(up)) end
  if vim.tbl_contains({ "src", "test", "tests", "source", "sources" }, name) then return up end
  return src
end

--- Topmost Maven project that contains `path` as a module, else the Gradle build, else the repository or directory.
function M.root(path)
  local dir = vim.fs.dirname(path)
  local best
  for d in vim.iter({ { dir }, vim.iter(vim.fs.parents(dir .. "/x")):totable() }):flatten() do
    if vim.uv.fs_stat(d .. "/pom.xml") then
      if not best then
        best = d
      else
        local f = io.open(d .. "/pom.xml")
        local pom = f and f:read("*a") or ""
        if f then f:close() end
        for m in pom:gmatch("<module>%s*(.-)%s*</module>") do
          if vim.startswith(best .. "/", vim.fs.normalize(d .. "/" .. m) .. "/") then best = d break end
        end
      end
    end
    if vim.uv.fs_stat(d .. "/.git") then break end
  end
  if best then return best end
  local gradle = gradle_root(dir)
  if gradle then return gradle end
  local repo = vim.fs.root(path, { ".git" })
  local plain = (path:match("%.java$") or path:match("%.groovy$")) and plain_root(path, dir)
  -- A project in a subfolder of the repository, or one without a repository.
  if plain and (not repo or plain ~= repo and vim.startswith(plain, repo .. "/")) then return plain end
  return repo or plain or dir
end

--- application.yml, bootstrap-dev.properties and the like, inside a Maven project.
function M.is_spring_config(path)
  local name = vim.fs.basename(path)
  if not (name:match("%.ya?ml$") or name:match("%.properties$")) then return false end
  local stem = name:gsub("%.%w+$", "")
  return (stem:match("^application%-?") or stem:match("^bootstrap%-?")) ~= nil and (stem == "application" or stem == "bootstrap" or stem:match("^%a+%-") ~= nil) and vim.fs.root(path, vim.list_extend({ "pom.xml" }, GRADLE)) ~= nil
end

function M.is_library(path) return vim.startswith(path, M.cache .. "/library/") end

---@param buf? integer
---@return vim.lsp.Client?
function M.client(buf)
  return vim.lsp.get_clients({ name = "cafebabe", bufnr = buf or vim.api.nvim_get_current_buf() })[1] or vim.lsp.get_clients({ name = "cafebabe" })[1]
end

--- Sends a custom request; `cb` runs only on success.
function M.request(method, params, cb, buf)
  local c = M.client(buf)
  if not c then return vim.notify("cafebabe is not running in this buffer", vim.log.levels.WARN) end
  c:request(method, params, function(err, result)
    if err then return vim.notify(err.message, vim.log.levels.ERROR, { title = "cafebabe" }) end
    if cb then cb(result ~= vim.NIL and result or nil, c) end
  end)
  return c
end

function M.enable()
  local o = config.options
  vim.lsp.config("cafebabe", {
    cmd = function(dispatchers) return vim.lsp.rpc.start(M.command(), dispatchers) end,
    filetypes = { "java", "groovy", "xml", "yaml", "jproperties" },
    root_dir = function(buf, on_dir)
      local path = vim.api.nvim_buf_get_name(buf)
      if path == "" or path:match("^%a[%w+.-]*://") or vim.bo[buf].buftype ~= "" then return end
      if vim.bo[buf].filetype == "xml" and vim.fs.basename(path) ~= "pom.xml" then return end
      if M.is_gradle_file(path) then return end -- build scripts are not project code
      if (vim.bo[buf].filetype == "yaml" or vim.bo[buf].filetype == "jproperties") and not M.is_spring_config(path) then return end
      if not M.built() then
        return vim.notify_once("cafebabe's server is not built yet: run :Lazy build nvim-cafebabe", vim.log.levels.ERROR)
      end
      path = vim.fs.normalize(path)
      if M.is_library(path) then
        if vim.bo[buf].filetype ~= "java" and vim.bo[buf].filetype ~= "groovy" then return end
        -- Library files belong to the project they were reached from.
        local c = vim.lsp.get_clients({ name = "cafebabe" })[1]
        local root = M.current or c and c.config.root_dir
        return root and on_dir(root)
      end
      on_dir(M.root(path))
    end,
    init_options = {
      cache = M.cache,
      jdk = o.jdk and vim.fs.normalize(o.jdk) or nil,
      mvn = o.maven.command,
      gradle = o.gradle.command,
      profiles = o.maven.profiles,
      autoImport = o.maven.auto_import,
      generateSources = o.maven.generate_sources,
      downloadSources = o.maven.download_sources,
      spring = o.diagnostics.spring and "on" or "off",
      inspect = o.diagnostics.inspections ~= false,
      inspections = next(o.diagnostics.inspections or {}) and o.diagnostics.inspections or nil,
      groovyUnresolved = o.diagnostics.groovy_unresolved,
      format = { profile = o.format.profile and vim.fs.normalize(o.format.profile) or nil, profileName = o.format.profile_name, lineLength = o.format.line_length,
        groovy = { indentLabels = o.format.groovy.indent_labels, alignTables = o.format.groovy.align_tables, tabSize = o.format.groovy.indent_size } },
    },
    on_exit = function(code, signal, id) require("cafebabe.status").exited(code, signal, id) end,
    handlers = {
      ["cafebabe/project"] = function(_, p, ctx)
        local c = vim.lsp.get_client_by_id(ctx.client_id)
        if c then M.projects[p.root] = p end
        vim.api.nvim_exec_autocmds("User", { pattern = "CafebabeProject", data = p })
      end,
      ["cafebabe/test"] = function(_, e) require("cafebabe.test").event(e) end,
      ["cafebabe/sources"] = function(_, p, ctx) require("cafebabe.library").downloaded(p, ctx.client_id) end,
      ["cafebabe/status"] = function(_, p) M.status = p.text end,
    },
    commands = {
      ["cafebabe.renameAt"] = function(cmd)
        local a = cmd.arguments[1]
        if vim.uri_from_bufnr(0) ~= a.uri then return end
        local line = vim.api.nvim_buf_get_lines(0, a.line, a.line + 1, false)[1] or ""
        vim.api.nvim_win_set_cursor(0, { a.line + 1, vim.str_byteindex(line, "utf-16", a.character, false) })
        vim.lsp.buf.rename()
      end,
      ["cafebabe.downloadSources"] = function() require("cafebabe.library").download() end,
      ["cafebabe.createTest"] = function(cmd) require("cafebabe.test").create(cmd.arguments[1].type) end,
    },
  })
  vim.lsp.enable("cafebabe")
end

function M.restart()
  for _, c in ipairs(vim.lsp.get_clients({ name = "cafebabe" })) do c:stop(true) end
  vim.defer_fn(function()
    for _, b in ipairs(vim.api.nvim_list_bufs()) do
      if vim.api.nvim_buf_is_loaded(b) and vim.tbl_contains({ "java", "groovy", "xml", "yaml", "jproperties" }, vim.bo[b].filetype) then
        vim.api.nvim_exec_autocmds("FileType", { buffer = b, group = "nvim.lsp.enable", modeline = false })
      end
    end
  end, 500)
end

return M
