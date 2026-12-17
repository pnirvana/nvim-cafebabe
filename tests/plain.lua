-- Projects without Maven or Gradle: nvim --clean --headless -l tests/plain.lua
-- Takes commons-lang3 3.14.0 and JUnit 5.10.2 from ~/.m2.
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.o.swapfile = false
vim.cmd("filetype plugin on")
local work = vim.uv.fs_realpath(vim.fn.mkdir(vim.fn.tempname(), "p") == 1 and vim.fs.dirname(vim.fn.tempname())) .. "/plain"
vim.fn.delete(work, "rf")
vim.fn.system({ "cp", "-R", root .. "/testdata/plain", work })
local m2 = vim.fs.normalize("~/.m2/repository")
local function jar(g, a, v) return ("%s/%s/%s/%s/%s-%s.jar"):format(m2, g:gsub("%.", "/"), a, v, a, v) end
local lang = jar("org.apache.commons", "commons-lang3", "3.14.0")
local function copy(from, dir)
  vim.fn.mkdir(dir, "p")
  vim.fn.system({ "cp", from, dir .. "/" })
end

local notes, failed = {}, 0
vim.notify = function(m) notes[#notes + 1] = m end
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end
local function wait(f, ms) return vim.wait(ms or 60000, f, 50) end
local function errors() return vim.tbl_map(function(d) return d.message end, vim.diagnostic.get(0, { severity = 1 })) end
local function definition(text)
  local pos = vim.fn.searchpos("\\V" .. text, "cw")
  vim.api.nvim_win_set_cursor(0, { pos[1], pos[2] - 1 })
  local c = vim.lsp.get_clients({ name = "cafebabe", bufnr = 0 })[1]
  if not c then return "" end
  local r = c:request_sync("textDocument/definition", vim.lsp.util.make_position_params(0, c.offset_encoding), 20000)
  return r and r.result and r.result[1] and (r.result[1].uri or r.result[1].targetUri) or ""
end
local function stop()
  for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
  vim.wait(500)
  vim.cmd("silent! %bwipeout!")
end

require("cafebabe").setup()
local server = require("cafebabe.server")

-- src, test and lib, no repository around it
local hello = work .. "/hello"
local main = hello .. "/src/com/acme/Main.java"
vim.cmd.edit(main)
check("the root follows from the package", server.root(main) == hello, server.root(main))
check("is known as a plain project", wait(function() return server.projects[hello] and server.projects[hello].tool == "plain" end), server.projects[hello])
check("the same package is found", wait(function() return definition("Util.name"):find("hello/src/com/acme/Util.java", 1, true) end, 20000), errors())
check("a missing library is reported", wait(function() return vim.iter(errors()):any(function(e) return e:find("org.apache.commons.lang3") end) end, 20000), errors())
copy(lang, hello .. "/lib")
for _, j in ipairs({ jar("org.junit.jupiter", "junit-jupiter-api", "5.10.2"), jar("org.opentest4j", "opentest4j", "1.3.0"), jar("org.junit.platform", "junit-platform-commons", "1.10.2"), jar("org.apiguardian", "apiguardian-api", "1.1.2") }) do copy(j, hello .. "/lib/test") end
server.request("cafebabe/rescan", vim.empty_dict())
check("jars put into lib are noticed", wait(function() return #errors() == 0 end, 30000), errors())
check("and lead into the library", definition("StringUtils.cap"):find("commons", 1, true), definition("StringUtils.cap"))

local done
vim.api.nvim_create_autocmd("User", { pattern = "CafebabeTestDone", callback = function(e) done = e.data end })
vim.cmd.edit(hello .. "/test/com/acme/UtilTest.java")
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end, 10000)
check("tests compile against the test folder", wait(function() return #errors() == 0 end, 20000), errors())
require("cafebabe.test").file()
check("and run", wait(function() return done end, 120000) and done.passed == 1, { done, notes })
check("classes go to out", vim.uv.fs_stat(hello .. "/out/production/hello/com/acme/Util.class") and vim.uv.fs_stat(hello .. "/out/test/hello/com/acme/UtilTest.class"), vim.fn.glob(hello .. "/out/**", true, true))
stop()

-- Eclipse, also what VS Code's Java support writes
local eclipse = work .. "/eclipse"
copy(lang, eclipse .. "/jars")
vim.cmd.edit(eclipse .. "/unit/com/acme/ShopCheck.java")
check("Eclipse: the root has the .classpath", server.root(vim.api.nvim_buf_get_name(0)) == eclipse, server.root(vim.api.nvim_buf_get_name(0)))
check("Eclipse: test folder sees the code", wait(function() return server.projects[eclipse] and definition("Shop()"):find("eclipse/java/com/acme/Shop.java", 1, true) end), errors())
vim.cmd.edit(eclipse .. "/java/com/acme/Shop.java")
check("Eclipse: libraries from the .classpath", wait(function() return #errors() == 0 and definition("StringUtils.up"):find("commons", 1, true) end, 20000), errors())
notes = {}
require("cafebabe.build").build({ all = true })
check("Eclipse: builds into its output folder", wait(function() return vim.uv.fs_stat(eclipse .. "/bin/com/acme/Shop.class") end, 30000), notes)
stop()

-- IntelliJ
local idea = work .. "/idea"
copy(lang, idea .. "/third-party")
vim.cmd.edit(idea .. "/code/com/acme/Shop.java")
check("IntelliJ: the root has the .iml", server.root(vim.api.nvim_buf_get_name(0)) == idea, server.root(vim.api.nvim_buf_get_name(0)))
check("IntelliJ: libraries and level from the project files", wait(function() return server.projects[idea] and #errors() == 0 and definition("StringUtils.up"):find("commons", 1, true) end), errors())
local p = server.projects[idea] or { modules = { {} } }
check("IntelliJ: language level", p.modules[1].level == 17, p.modules[1].level)
stop()

vim.fn.delete(work, "rf")
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
