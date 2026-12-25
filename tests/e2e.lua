-- End-to-end check in a real Neovim: nvim --clean --headless -l tests/e2e.lua [path to nvim-dap]
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
if arg[1] then vim.opt.rtp:append(arg[1]) end
vim.o.swapfile = false
vim.o.columns, vim.o.lines = 160, 50
vim.cmd("filetype plugin on | syntax on")

local work = vim.uv.fs_realpath(vim.fn.mkdir(vim.fn.tempname(), "p") == 1 and vim.fs.dirname(vim.fn.tempname())) .. "/sample"
vim.fn.system({ "cp", "-R", root .. "/testdata/sample", work })
for _, d in ipairs(vim.fn.glob(work .. "/**/target", true, true)) do vim.fn.delete(d, "rf") end

local notes = {}
vim.notify = function(m) notes[#notes + 1] = m end
vim.notify_once = vim.notify
local failed = 0
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end
local function wait(f, ms) return vim.wait(ms or 60000, f, 50) end
local function goto_(text, offset)
  local pos = vim.fn.searchpos("\\V" .. text, "cw")
  vim.api.nvim_win_set_cursor(0, { pos[1], pos[2] - 1 + (offset or 0) })
end
local function noted(p) for _, n in ipairs(notes) do if n:find(p) then return true end end return false end

require("cafebabe").setup({ test = { open = "failure" } })
local spec = work .. "/app/src/test/groovy/shop/app/CheckoutSpec.groovy"
vim.cmd.edit(spec)
local server = require("cafebabe.server")
check("project is imported", wait(function() return server.projects[work] and server.projects[work].maven end), { server.projects, vim.fn.readfile(server.log) })
check("root is the reactor", server.client().config.root_dir == work, server.client().config.root_dir)
check("keymaps exist", vim.fn.maparg("<leader>tr", "n") ~= "" or #vim.api.nvim_buf_get_keymap(0, "n") > 10)
local sns = vim.api.nvim_get_namespaces()["cafebabe.test.signs"]
check("test signs", wait(function() return #vim.api.nvim_buf_get_extmarks(0, sns, 0, -1, {}) == 4 end, 10000), vim.api.nvim_buf_get_extmarks(0, sns, 0, -1, {}))

goto_("checkout.total()", 10)
vim.lsp.buf.definition()
check("definition goes from Spock to Java", wait(function() return vim.api.nvim_buf_get_name(0):match("Checkout%.java$") end, 10000), vim.api.nvim_buf_get_name(0))
goto_("new ArrayList", 5)
vim.lsp.buf.definition()
check("definition opens JDK source", wait(function() return vim.api.nvim_buf_get_name(0):match("ArrayList%.java$") end, 20000), vim.api.nvim_buf_get_name(0))
check("library source is read-only", not vim.bo.modifiable)
check("library buffer has the server", wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) == 1 end, 5000))
vim.cmd.buffer(vim.fn.bufnr(spec))

local done
vim.api.nvim_create_autocmd("User", { pattern = "CafebabeTestDone", callback = function(e) done = e.data end })
local test = require("cafebabe.test")
test.file()
check("spec runs", wait(function() return done end), notes)
check("results", done and done.passed == 3 and done.failed == 1, done)
local tree = vim.fn.bufnr("$") and vim.iter(vim.api.nvim_list_bufs()):find(function(b) return vim.bo[b].filetype == "cafebabe-tests" end)
vim.wait(200)
check("test window lists features", tree and table.concat(vim.api.nvim_buf_get_lines(tree, 0, -1, false), "\n"):find("this one fails on purpose"), tree and vim.api.nvim_buf_get_lines(tree, 0, -1, false))
local out = vim.iter(vim.api.nvim_list_bufs()):find(function(b) return vim.bo[b].filetype == "cafebabe-output" end)
check("output shows the failed condition", out and table.concat(vim.api.nvim_buf_get_lines(out, 0, -1, false), "\n"):find("Condition not satisfied"), out and vim.api.nvim_buf_get_lines(out, 0, 10, false))
check("failure is a diagnostic on its line", wait(function() local d = vim.diagnostic.get(vim.fn.bufnr(spec), { severity = 1 }) return d[1] and d[1].lnum == 27 end, 5000), vim.diagnostic.get(vim.fn.bufnr(spec)))
check("focus stays in the code", vim.api.nvim_buf_get_name(0) == spec, vim.api.nvim_buf_get_name(0))
if os.getenv("SHOW") then
  for _, b in ipairs({ tree, out }) do io.stdout:write(table.concat(vim.api.nvim_buf_get_lines(b, 0, -1, false), "\n") .. "\n----\n") end
end

done = nil
test.failed()
check("rerun failed runs one test", wait(function() return done end) and done.failed == 1 and done.passed == 0, done)
done = nil
goto_("adds #count items")
test.nearest()
check("nearest runs the feature with its iterations", wait(function() return done end) and done.passed == 2 and done.failed == 0, done)

if arg[1] then
  local dap = require("dap")
  goto_("checkout.add(item)")
  dap.set_breakpoint()
  local stopped
  dap.listeners.after.event_stopped.e2e = function(_, b) stopped = b end
  test.nearest({ debug = true })
  check("debugging stops at the breakpoint", wait(function() return stopped and dap.session() and dap.session().current_frame end), { stopped, notes })
  check("in the right line", dap.session() and dap.session().current_frame and dap.session().current_frame.line == 15, dap.session() and dap.session().current_frame)
  local checkout = work .. "/app/src/main/java/shop/app/Checkout.java"
  local text = vim.fn.readfile(checkout)
  vim.fn.writefile(vim.split(table.concat(text, "\n"):gsub("return prices.total%(items%)", "return 1 * prices.total(items)"), "\n"), checkout)
  notes = {}
  require("cafebabe.build").hotswap()
  check("hot swap", wait(function() return noted("Reloaded") or noted("failed") end) and noted("Reloaded"), notes)
  vim.fn.writefile(text, checkout)
  done = nil
  dap.clear_breakpoints()
  dap.continue()
  check("and finishes", wait(function() return done end), done)
end

vim.cmd.edit(work .. "/app/src/main/java/shop/app/Checkout.java")
local b = require("cafebabe.build")
goto_("return prices.total(items)")
vim.api.nvim_set_current_line("        return prices.totl(items);")
check("diagnostics while typing", wait(function() return #vim.diagnostic.get(0, { severity = 1 }) == 1 end, 10000), vim.diagnostic.get(0))
b.build()
check("build error lands in quickfix", wait(function() return #vim.fn.getqflist() > 0 end), notes)
vim.cmd("cclose")
vim.api.nvim_set_current_line("        return prices.total(items);")
notes = {}
b.build()
check("build recovers", wait(function() return noted("Compiled") end), notes)
b.run({ args = {} })
check("main class prints", wait(function()
  return vim.iter(vim.api.nvim_list_bufs()):any(function(x) return vim.bo[x].buftype == "terminal" and table.concat(vim.api.nvim_buf_get_lines(x, 0, -1, false), "\n"):find("Total: 720") end)
end), notes)

vim.lsp.buf.format({ name = "cafebabe" })
local maven = require("cafebabe.maven")
maven.toggle()
local mb = vim.api.nvim_get_current_buf()
check("Maven window", vim.bo[mb].filetype == "cafebabe-maven" and table.concat(vim.api.nvim_buf_get_lines(mb, 0, -1, false), "\n"):find("package"), vim.api.nvim_buf_get_lines(mb, 0, -1, false))
if os.getenv("SHOW") then io.stdout:write(table.concat(vim.api.nvim_buf_get_lines(mb, 0, -1, false), "\n") .. "\n") end
maven.toggle()
notes = {}
maven.run({ "-o", "-q", "compile" }, { module = "shop:app", also_make = true })
check("mvn goal runs", wait(function() return noted("finished") or noted("failed") end) and noted("finished"), notes)
local pom = work .. "/app/pom.xml"
vim.cmd.edit(pom)
maven.insert("org.slf4j", "slf4j-api", "2.0.13")
check("dependency is inserted", table.concat(vim.api.nvim_buf_get_lines(0, 0, -1, false), "\n"):find("slf4j%-api</artifactId>\n%s+<version>2.0.13</version>\n    </dependency>\n  </dependencies>"), vim.api.nvim_buf_get_lines(0, 0, -1, false))

vim.cmd.edit(work .. "/core/src/main/java/shop/Item.java")
local symbols = (server.client():request_sync("textDocument/documentSymbol", { textDocument = vim.lsp.util.make_text_document_params() }, 60000, 0) or {}).result or {}
local function member(ss, name, detail)
  for _, s in ipairs(ss) do if s.name == name and (not detail or (s.detail or ""):find(detail, 1, true)) then return s end end
end
local item = member(symbols, "Item") or { children = {} }
local getter, builder, equals = member(item.children, "getName", "Lombok"), member(item.children, "ItemBuilder"), member(item.children, "equals")
local function at(s) local p = s.selectionRange.start return vim.api.nvim_buf_get_lines(0, p.line, p.line + 1, false)[1]:sub(p.character + 1, s.selectionRange["end"].character) end
check("outline shows Lombok members", getter and builder and member(builder.children, "build") and equals and member(item.children, "Item", "String name, int cents)"), item.children)
check("Lombok members point at their cause", getter and at(getter) == "name" and equals and at(equals) == "@Data" and builder and at(builder) == "@Builder", item.children)
check("written members stay plain", member(item.children, "name") and not member(item.children, "name").detail:find("Lombok"), item.children)

vim.cmd.edit(work .. "/app/src/test/groovy/shop/app/NewSpec.groovy")
check("new files get a template", vim.api.nvim_buf_get_lines(0, 4, 5, false)[1] == "class NewSpec extends Specification {", vim.api.nvim_buf_get_lines(0, 0, -1, false))

for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
vim.fn.delete(work, "rf")
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
vim.cmd(failed == 0 and "qa!" or "cq")
