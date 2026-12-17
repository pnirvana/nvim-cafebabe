-- Gradle builds: nvim --clean --headless -l tests/gradle.lua
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.o.swapfile = false
vim.cmd("filetype plugin on")
local work = vim.uv.fs_realpath(vim.fn.mkdir(vim.fn.tempname(), "p") == 1 and vim.fs.dirname(vim.fn.tempname())) .. "/gradle-sample"
vim.fn.delete(work, "rf")
vim.fn.system({ "cp", "-R", root .. "/testdata/gradle", work })
for _, d in ipairs(vim.list_extend(vim.fn.glob(work .. "/**/build", true, true), { work .. "/.gradle" })) do vim.fn.delete(d, "rf") end

local notes, failed = {}, 0
vim.notify = function(m) notes[#notes + 1] = m end
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end
local function wait(f, ms) return vim.wait(ms or 180000, f, 50) end
local function errors() return vim.tbl_map(function(d) return d.message end, vim.diagnostic.get(0, { severity = 1 })) end
local function definition(text)
  local pos = vim.fn.searchpos("\\V" .. text, "cw")
  vim.api.nvim_win_set_cursor(0, { pos[1], pos[2] - 1 })
  local c = vim.lsp.get_clients({ name = "cafebabe", bufnr = 0 })[1]
  if not c then return "" end
  local r = c:request_sync("textDocument/definition", vim.lsp.util.make_position_params(0, c.offset_encoding), 20000)
  return r and r.result and r.result[1] and (r.result[1].uri or r.result[1].targetUri) or ""
end

require("cafebabe").setup()
local server = require("cafebabe.server")
local app, greeter = work .. "/app/src/main/java/g/app/App.java", work .. "/core/src/main/java/g/core/Greeter.java"
vim.cmd.edit(app)
check("the root is the settings folder", server.root(app) == work, server.root(app))
local function project() return server.projects[work] end
check("imported", wait(function() return project() and project().maven end), notes)
local p = project() or { modules = {} }
check("as a Gradle build", p.tool == "gradle" and type(p.mavenVersion) == "string" and p.mvn[1] == work .. "/gradlew", { p.tool, p.mvn, p.mavenVersion })
check("with all projects", vim.deep_equal(vim.tbl_map(function(m) return m.path end, p.modules), { ":", ":core", ":app" }), vim.tbl_map(function(m) return m.path end, p.modules))
check("the generator has run", wait(function() return vim.uv.fs_stat(work .. "/core/build/generated/sources/version/g/core/gen/Version.java") end, 120000), notes)

check("no errors in the application", wait(function() return #errors() == 0 and definition("Greeter()"):find("core/src/main/java", 1, true) end, 30000), { errors(), notes })
vim.cmd.edit(greeter)
check("nor in the project it needs", wait(function() return #errors() == 0 and definition("Version.NUMBER"):find("generated/sources/version", 1, true) end, 30000), { errors(), definition("Version.NUMBER") })
check("libraries are found", definition("StringUtils.cap"):find("commons", 1, true), definition("StringUtils.cap"))

local done
vim.api.nvim_create_autocmd("User", { pattern = "CafebabeTestDone", callback = function(e) done = e.data end })
vim.cmd.edit(work .. "/core/src/test/groovy/g/core/GreeterSpec.groovy")
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end, 10000)
require("cafebabe.test").file()
check("a Spock test runs with the test task's settings", wait(function() return done end, 120000) and done.passed == 1 and done.failed == 0, { done, notes, vim.fn.getqflist() })
done = nil
vim.cmd.edit(work .. "/app/src/test/java/g/app/AppTest.java")
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end, 10000)
require("cafebabe.test").file()
check("JUnit tests see the resources", wait(function() return done end, 120000) and done.passed == 2 and done.failed == 0, { done, notes, vim.fn.getqflist() })
check("which are where Gradle puts them", vim.uv.fs_stat(work .. "/app/build/resources/main/app.properties") ~= nil)
check("and classes too", vim.uv.fs_stat(work .. "/core/build/classes/java/main/g/core/Greeter.class") ~= nil)

-- The tool window lists the projects' tasks and runs them
local V = require("cafebabe.maven")
V.toggle()
local text = table.concat(vim.api.nvim_buf_get_lines(0, 0, -1, false), "\n")
check("the window shows tasks", text:find("Tasks", 1, true) and text:find("build", 1, true) and not text:find("Lifecycle", 1, true), text)
vim.cmd("close")
vim.cmd.edit(greeter)
notes = {}
V.run({ "classes" }, { module = p.modules[2].id })
check("a task runs in its project", wait(function() return vim.iter(notes):any(function(n) return n:find("gradle classes") end) end, 120000) and vim.iter(notes):any(function(n) return n == "gradle classes finished" end), notes)
vim.cmd.edit(work .. "/core/build.gradle")
V.insert("org.example", "thing", "1.2")
check("dependencies are added to the build script", vim.fn.getline(vim.fn.search("org.example", "n")) == "    implementation 'org.example:thing:1.2'", vim.api.nvim_buf_get_lines(0, 0, -1, false))
vim.cmd("silent edit!")

-- A change to a build script is imported again
vim.cmd.edit(work .. "/build.gradle")
vim.cmd([[silent %s/version = '1.0'/version = '2.0'/]])
vim.cmd("silent write")
check("a changed build script is imported", wait(function() return project() and project().modules[2] and project().modules[2].version == "2.0" end, 120000), { notes })
local built = vim.system({ work .. "/gradlew", "-q", "build" }, { cwd = work, text = true }):wait(300000)
check("Gradle itself builds what was compiled here", built.code == 0, (built.stdout or "") .. (built.stderr or ""))

for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
vim.wait(300)
vim.fn.delete(work, "rf")
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
