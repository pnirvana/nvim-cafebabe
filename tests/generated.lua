-- Code from Maven plugins and annotation processors: nvim --clean --headless -l tests/generated.lua
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.o.swapfile = false
vim.cmd("filetype plugin on")
local work = vim.uv.fs_realpath(vim.fn.mkdir(vim.fn.tempname(), "p") == 1 and vim.fs.dirname(vim.fn.tempname())) .. "/generated"
vim.fn.system({ "cp", "-R", root .. "/testdata/generated", work })
for _, d in ipairs(vim.fn.glob(work .. "/**/target", true, true)) do vim.fn.delete(d, "rf") end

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
local java, spec = work .. "/app/src/main/java/gen/app/Users.java", work .. "/app/src/test/groovy/gen/app/UsersSpec.groovy"
vim.cmd.edit(java)
check("imported", wait(function() return server.projects[work] and server.projects[work].maven end), notes)
check("plugins have generated code", wait(function() return vim.uv.fs_stat(work .. "/api/target/avro-java/gen/api/User.java") and vim.uv.fs_stat(work .. "/app/target/generated-test-sources/names/gen/app/Names.java") end), notes)
check("and so has the annotation processor", wait(function() return vim.uv.fs_stat(work .. "/app/target/generated-sources/annotations/gen/app/UsersImpl.java") end), notes)
check("no errors in Java", wait(function() return #vim.diagnostic.get(0) >= 0 and #errors() == 0 and definition("User user"):find("avro-java", 1, true) end, 20000), { errors(), notes })
check("leads to the output folder of a plugin", definition("User user"):find("avro-java/gen/api/User.java", 1, true), definition("User user"))
check("to the processor's code", definition("UsersImpl"):find("generated-sources/annotations", 1, true), definition("UsersImpl"))
check("to a folder of build-helper", definition("Extra.hello"):find("src/extra/java", 1, true), definition("Extra.hello"))
vim.cmd.edit(spec)
check("to generated test code from Groovy", wait(function() return definition("Names.FIRST"):find("generated-test-sources/names", 1, true) end, 10000), definition("Names.FIRST"))
vim.wait(1500)
check("no errors in Groovy", #errors() == 0, errors())

local done
vim.api.nvim_create_autocmd("User", { pattern = "CafebabeTestDone", callback = function(e) done = e.data end })
require("cafebabe.test").file()
check("tests run with it", wait(function() return done end, 90000) and done.passed == 1 and done.failed == 0, { done, notes, vim.fn.getqflist() })
-- The processor writes its file again although it belongs to the sources by now.
vim.cmd.edit(java)
vim.fn.append(vim.fn.line("$") - 1, { "", "    static int more() { return 1; }" })
vim.cmd("silent write")
done = nil
vim.cmd.edit(spec)
require("cafebabe.test").file()
check("also after a change to a processed class", wait(function() return done end, 60000) and done.passed == 1, { done, notes, vim.tbl_map(function(q) return q.text end, vim.fn.getqflist()) })

done = nil
require("cafebabe.build").build({ full = true })
wait(function() return vim.iter(notes):any(function(n) return n:find("Compiled") or n:find("ailed") end) end, 30000)
check("a full build passes", vim.iter(notes):all(function(n) return not n:lower():find("fail") end) and #vim.fn.getqflist() == 0 and vim.uv.fs_stat(work .. "/app/target/generated-sources/annotations/gen/app/UsersImpl.java"), { notes, #vim.fn.getqflist() })

-- A folder that a build makes later
local later = work .. "/app/target/generated-sources/later/gen/later"
vim.fn.mkdir(later, "p")
vim.fn.writefile({ "package gen.later;", "public class Later { }" }, later .. "/Later.java")
server.request("cafebabe/rescan", vim.empty_dict())
vim.cmd.edit(java)
vim.fn.append(vim.fn.line("$") - 1, { "", "    static gen.later.Later later() { return null; }" })
check("new folders are noticed", wait(function() return definition("later.Later"):find("generated%-sources") or definition("Later later"):find("generated%-sources/later") end, 10000), { definition("Later later"), errors() })
vim.cmd("silent undo")
vim.cmd("silent write")

-- After mvn clean, opening the project makes the code again
for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
vim.wait(1000)
vim.cmd("silent! %bwipeout!")
vim.fn.delete(work .. "/api/target", "rf")
vim.fn.delete(work .. "/app/target", "rf")
vim.cmd.edit(java)
check("after a clean it comes back", wait(function() return vim.uv.fs_stat(work .. "/api/target/avro-java/gen/api/User.java") and vim.uv.fs_stat(work .. "/app/target/generated-sources/annotations/gen/app/UsersImpl.java") end, 120000), notes)
check("without complaints", not vim.iter(notes):any(function(n) return n:find("could not") or n:find("build failed") end), notes)

-- Generators that are not run: what a build outside the editor has compiled is enough
for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
vim.wait(1000)
vim.cmd("silent! %bwipeout!")
local other = work .. "-off"
vim.fn.system({ "cp", "-R", root .. "/testdata/generated", other })
for _, d in ipairs(vim.fn.glob(other .. "/*/target", true, true)) do vim.fn.delete(d, "rf") end
require("cafebabe").setup({ maven = { generate_sources = false } })
vim.cmd.edit(other .. "/app/src/main/java/gen/app/Users.java")
check("nothing is generated when switched off", wait(function() return server.projects[other] and server.projects[other].maven and #errors() > 0 end, 60000) and not vim.uv.fs_stat(other .. "/api/target/avro-java"), { errors(), notes })
local built = vim.system({ "mvn", "-B", "-q", "compile" }, { cwd = other, text = true }):wait()
check("mvn compile", built.code == 0, built.stdout)
server.request("cafebabe/rescan", vim.empty_dict())
check("classes compiled meanwhile are known", wait(function() return #errors() == 0 end, 20000), errors())
check("their source is found in the build folder", definition("User user"):find("target/avro-java", 1, true), definition("User user"))
vim.fn.delete(other .. "/api/target/avro-java", "rf")
server.request("cafebabe/rescan", vim.empty_dict())
check("or decompiled", wait(function() return definition("User user"):find("decompiled/gen/api/User.java", 1, true) end, 20000), definition("User user"))
check("still without errors", #errors() == 0, errors())
vim.fn.delete(other, "rf")

for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
vim.wait(300)
vim.fn.delete(work, "rf")
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
