-- Spring and Lombok in a real Neovim: nvim --clean --headless -l tests/spring.lua
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.o.swapfile = false
vim.cmd("filetype plugin on")
local tmp = vim.fn.tempname()
vim.fn.mkdir(tmp, "p")
local work = vim.uv.fs_realpath(tmp) .. "/spring"
vim.fn.system({ "cp", "-R", root .. "/testdata/spring", work })
vim.fn.delete(work .. "/target", "rf")

local notes, failed = {}, 0
vim.notify = function(m) notes[#notes + 1] = m end
vim.notify_once = vim.notify
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end
local function wait(f, ms) return vim.wait(ms or 60000, f, 50) end
local function goto_(text, offset)
  local pos = vim.fn.searchpos("\\V" .. text, "cw")
  vim.api.nvim_win_set_cursor(0, { pos[1], pos[2] - 1 + (offset or 0) })
end
local function at(file, line) return function() return vim.api.nvim_buf_get_name(0):match("[^/]+$") == file and vim.api.nvim_win_get_cursor(0)[1] == line end end
local function edit(path)
  vim.cmd.edit(path)
  wait(function() return #vim.lsp.get_clients({ name = "cafebabe", bufnr = 0 }) > 0 end, 5000)
end
local function here() return { vim.api.nvim_buf_get_name(0), vim.api.nvim_win_get_cursor(0) } end

-- Classes picked in earlier runs would change the order of class search results.
vim.fn.delete(vim.fn.stdpath("state") .. "/cafebabe/class-picks.json")
require("cafebabe").setup({})
local server = require("cafebabe.server")
local yml = work .. "/src/main/resources/application.yml"
vim.cmd.edit(yml)
check("configuration file starts the server", wait(function() return server.projects[work] and server.projects[work].maven end), vim.fn.readfile(server.log))
local status = require("cafebabe.status")
check("status is ready", wait(function() return status.get().state == "ready" end, 10000) and require("cafebabe").status() == "✓ cafebabe", status.get())
local pid = vim.api.nvim_get_proc_children(vim.fn.getpid())[1]
vim.uv.kill(pid, "sigstop")
vim.lsp.buf.hover()
check("status shows a slow answer", wait(function() return status.get().text == "working" end, 3000), status.get())
vim.uv.kill(pid, "sigcont")
check("and recovers", wait(function() return status.get().state == "ready" end, 5000), status.get())
goto_("display-name", 2)
vim.lsp.buf.definition()
check("key leads to its field", wait(at("ShopProperties.java", 16), 10000), here())

edit(yml)
goto_("display-name")
vim.api.nvim_set_current_line("  display-nam: x")
check("misspelt key is reported", wait(function() local d = vim.diagnostic.get(0)[1] return d and d.message:find("did you mean 'shop.display%-name'") end, 10000), vim.diagnostic.get(0))
vim.lsp.buf.code_action({ apply = true })
check("and fixed", wait(function() return vim.api.nvim_get_current_line() == "  display-name: x" end, 5000), vim.api.nvim_get_current_line())
vim.cmd("edit!")

edit(work .. "/src/test/groovy/shop/CatalogSpec.groovy")
goto_("/api/products/$made", 3)
vim.lsp.buf.definition()
check("URL in a spec leads to the controller", wait(at("ProductController.java", 44), 10000), here())

edit(work .. "/src/main/java/shop/Catalog.java")
goto_("PriceService prices", 14)
vim.lsp.buf.implementation()
check("injection point leads to the primary bean", wait(at("StandardPrices.java", 8), 10000), here())

-- Inspections, with the beans of the real libraries.
local probe = work .. "/src/main/java/shop/Probe.java"
vim.fn.writefile(vim.split([[
package shop;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

@Service
public class Probe {
    @Value("shop.display-name") private String name;
    @Value("#{@catalog.all()}") private Object all;

    Probe(RestTemplateBuilder builder, RestTemplate template) { }
}]], "\n"), probe)
edit(probe)
local function found(id) for _, d in ipairs(vim.diagnostic.get(0)) do if d.code == id then return d end end end
check("missing library bean", wait(function() local d = found("SpringJavaInjectionPointsAutowiringInspection") return d and d.message:find("RestTemplate found") end, 15000), vim.diagnostic.get(0))
check("only that one", #vim.tbl_filter(function(d) return d.code == "SpringJavaInjectionPointsAutowiringInspection" end, vim.diagnostic.get(0)) == 1, vim.diagnostic.get(0))
goto_('"shop.display-name"', 3)
vim.lsp.buf.code_action({ apply = true, filter = function(a) return a.title:find("^Change to") end })
check("@Value gets its placeholder", wait(function() return vim.api.nvim_get_current_line():find('"${shop.display-name}"', 1, true) end, 5000), vim.api.nvim_get_current_line())
vim.api.nvim_buf_set_lines(0, 6, 8, false, { "import lombok.extern.log4j.Log4j;", "", "@Log4j", "@Service" })
check("@Log4j without its library is explained", wait(function() for _, d in ipairs(vim.diagnostic.get(0)) do if d.message:find("needs Log4j 1.x", 1, true) then return true end end end, 10000), vim.diagnostic.get(0))
check("once", #vim.tbl_filter(function(d) return d.message:find("log4j does not exist", 1, true) end, vim.diagnostic.get(0)) == 0, vim.diagnostic.get(0))
goto_("@Log4j")
local offered
vim.lsp.buf.code_action({ apply = true, filter = function(a) if a.title:find("^Use @") then offered = (offered or "") .. a.title .. ";" end return a.title:find("^Use @Slf4j") end })
check("and replaced", wait(function() return table.concat(vim.api.nvim_buf_get_lines(0, 0, 12, false), "\n"):find("import lombok.extern.slf4j.Slf4j;\n\n@Slf4j\n", 1, true) end, 5000), { offered, vim.api.nvim_buf_get_lines(0, 0, 12, false) })
goto_("template) { }", 12)
vim.api.nvim_buf_set_lines(0, vim.fn.line("$") - 1, -1, false, { "    void run() {", "        log.de", "    }", "}" })
local labels = {}
for _, r in pairs(vim.lsp.buf_request_sync(0, "textDocument/completion", { textDocument = { uri = vim.uri_from_bufnr(0) }, position = { line = vim.fn.line("$") - 3, character = 14 } }, 10000) or {}) do
  for _, i in ipairs(r.result and r.result.items or {}) do labels[i.label] = true end
end
check("generated logger is completed", labels.debug, labels)
vim.cmd("edit!")
wait(function() return found("SpringJavaInjectionPointsAutowiringInspection") end, 10000)
goto_('"shop.display-name"', 3)
vim.cmd([[silent! %s/"shop.display-name"/"${shop.display-name}"/]])
goto_("template) { }", 12)
vim.api.nvim_set_current_line("    int one = 1")
check("missing semicolon is reported", wait(function() local d = vim.diagnostic.get(0)[1] return d and d.message:find("';' expected", 1, true) end, 10000), vim.diagnostic.get(0))
vim.lsp.buf.code_action({ apply = true, filter = function(a) return a.isPreferred end })
check("and inserted", wait(function() return vim.api.nvim_get_current_line() == "    int one = 1;" end, 5000), vim.api.nvim_get_current_line())
vim.cmd("silent undo | silent undo")
goto_("@catalog.all", 10)
vim.lsp.buf.definition()
check("SpEL leads to the bean's method", wait(at("Catalog.java", 30), 10000), here())
edit(probe)
goto_("RestTemplateBuilder builder", 21)
vim.lsp.buf.implementation()
check("library bean leads to its auto-configuration", wait(function() return vim.api.nvim_buf_get_name(0):find("RestTemplateAutoConfiguration") end, 60000), here())
edit(probe)
vim.cmd("bwipeout!")
vim.fn.delete(probe)
wait(function() return false end, 500)

local items
vim.ui.select = function(list, o, cb) items = vim.tbl_map(o.format_item, list) cb(list[#list]) end
vim.cmd("Cafebabe endpoints")
check("endpoint picker", wait(function() return items end, 10000) and #items == 5 and items[5]:find("/api/products/{id}/price"), items)
check("picker jumps", wait(at("ProductController.java", 44), 5000), here())
items = nil
vim.cmd("Cafebabe beans")
check("bean picker", wait(function() return items end, 10000) and table.concat(items, "\n"):find("standardPrices%s+StandardPrices%s+primary"), items)

local picked
vim.ui.select = function(list, o, cb) items = vim.tbl_map(o.format_item, list) cb(picked(list)) end
local function class(query, want)
  items = nil
  picked = function(list) return vim.iter(list):find(function(x) return x.class == want end) end
  vim.cmd("Cafebabe class " .. query)
  wait(function() return items end, 20000)
end
class("ResTemp", "org.springframework.web.client.RestTemplate")
-- RestTemplateAutoConfiguration was opened above, and recently opened classes come first among equal matches.
check("class search finds dependencies", items and vim.iter(vim.list_slice(items, 1, 2)):any(function(x) return x:find("^RestTemplate  org.springframework.web.client  spring%-web%-") ~= nil end), items and vim.list_slice(items, 1, 5))
check("and opens them", wait(function() return vim.api.nvim_buf_get_name(0):find("/RestTemplate.java", 1, true) and vim.api.nvim_get_current_line():find("class RestTemplate") end, 60000), here())
class("util.map.ent", "java.util.Map$Entry")
check("class search finds nested JDK types", wait(function() return vim.api.nvim_buf_get_name(0):find("java/util/Map.java", 1, true) and vim.api.nvim_get_current_line():find("interface Entry") end, 20000), { items and vim.list_slice(items, 1, 5), here() })
class("ProdContr", "shop.web.ProductController")
check("class search puts the project first", items and items[1]:find("^ProductController  shop.web") and wait(function() return vim.api.nvim_buf_get_name(0):find("main/java/shop/web/ProductController.java", 1, true) end, 10000), { items, here() })
-- Down into a dependency's jar.
local maven = require("cafebabe.maven")
maven.toggle()
local window = vim.api.nvim_get_current_win()
local function lines() return vim.api.nvim_buf_get_lines(vim.api.nvim_win_get_buf(window), 0, -1, false) end
local function press(text)
  vim.api.nvim_set_current_win(window)
  local found
  wait(function()
    for i, l in ipairs(lines()) do if vim.trim(l:gsub("[▸▾]", "")):find(text) then found = i return true end end
  end, 20000)
  if not found then return end
  vim.api.nvim_win_set_cursor(window, { found, 0 })
  vim.api.nvim_feedkeys(vim.api.nvim_replace_termcodes("<cr>", true, false, true), "x", false)
  return true
end
check("jar unfolds into packages", press("^Dependencies") and press("^spring%-boot%-starter%-web") and press("^spring%-web ") and press("^spring%-web%-.*jar") and press("^org%.springframework$") and press("^web$") and press("^client$") and press("^RestTemplate$"), lines())
check("class in a jar opens beside the tree", wait(function() return vim.api.nvim_get_current_win() ~= window and vim.api.nvim_buf_get_name(0):find("web/client/RestTemplate.java", 1, true) end, 60000), here())
check("text file in a jar opens", press("^META%-INF$") and press("^spring$") and press("^aot.factories$") and wait(function() return vim.api.nvim_buf_get_name(0):find("%-files/META%-INF/spring/aot.factories") and not vim.bo.modifiable end, 10000), { lines(), here() })
-- Search in folded and transitive dependencies.
maven.toggle()
maven.toggle()
window = vim.api.nvim_get_current_win()
local function line() return vim.api.nvim_win_get_buf(window) == vim.api.nvim_get_current_buf() and vim.api.nvim_get_current_line() or "" end
check("nothing transitive is visible yet", not vim.iter(lines()):any(function(l) return l:find("jackson-annotations", 1, true) end), lines())
maven.find("jackson-annotations")
check("search unfolds the tree to a transitive dependency", line():find("^%s%s%s%s%s%s+▸ jackson%-annotations"), line())
maven.find("org.springframework:spring-core ")
local places = {}
for _ = 1, 6 do
  places[vim.api.nvim_win_get_cursor(window)[1]] = line()
  vim.api.nvim_feedkeys("n", "x", false)
end
check("n goes through all places that need it", vim.tbl_count(places) > 2 and vim.iter(vim.tbl_values(places)):all(function(l) return l:find("spring-core", 1, true) end), places)
maven.toggle()
edit(work .. "/src/main/java/shop/Product.java")
goto_("String title", 8)
vim.lsp.buf.rename("name")
local spec = work .. "/src/test/groovy/shop/CatalogSpec.groovy"
check("Lombok rename reaches the spec", wait(function()
  local t = table.concat(vim.api.nvim_buf_get_lines(vim.fn.bufadd(spec), 0, -1, false), "\n")
  return t:find("%.name%('Tea'%)") and t:find("withName%('Coffee'%)%.name")
end, 20000))
vim.cmd("silent wall")
edit(work .. "/src/main/java/shop/ShopProperties.java")
goto_("String displayName", 8)
vim.lsp.buf.rename("shopTitle")
check("property rename reaches application.yml", wait(function() return table.concat(vim.api.nvim_buf_get_lines(vim.fn.bufadd(yml), 0, -1, false), "\n"):find("shop%-title: Corner Shop") end, 20000))
vim.cmd("silent wall")

local done
vim.api.nvim_create_autocmd("User", { pattern = "CafebabeTestDone", callback = function(e) done = e.data end })
edit(spec)
-- "title" is also a key of the JSON the spec checks.
vim.cmd([[silent! %s/\[title: /[title: /]])
require("cafebabe.test").file()
check("Spring spec runs", wait(function() return done end, 120000), notes)
check("renamed code still passes", done and done.failed <= 1 and done.passed >= 2, done)
local function classes(query, all, extra)
  local r = server.client():request_sync("cafebabe/classes", vim.tbl_extend("force", { query = query, uri = vim.uri_from_bufnr(0), all = all }, extra or {}), 60000, 0)
  return r and r.result or {}
end
local function names(list, n)
  local out = {}
  for i = 1, math.min(n, #list) do out[i] = list[i].name end
  return out
end
local found = classes("controller", false)
check("class search stays in the project", #found == 1 and found[1].name == "ProductController" and found[1].project, found)
found = classes("controller", true)
local rank
for i, x in ipairs(found) do if x.name == "ProductController" then rank = rank or i end end
-- Only classes named exactly "Controller" may come first.
check("project classes come before library ones", rank and vim.iter({ unpack(found, 1, rank - 1) }):all(function(x) return x.name:match("[^.]+$") == "Controller" end), names(found, 8))
found = classes("string", true)
check("the class everyone uses comes first", found[1] and found[1].class == "java.lang.String", names(found, 5))
found = classes("list", true)
check("core JDK and top-level classes come before others of the same name", found[1] and found[1].class == "java.util.List", names(found, 5))
found = classes("controller", true, { picked = { ["org.springframework.web.servlet.mvc.Controller"] = 3 } })
check("classes picked before come first among equals", found[1] and found[1].class == "org.springframework.web.servlet.mvc.Controller", names(found, 4))
found = classes("prices", false, { recent = { vim.uv.fs_realpath(work .. "/src/main/java/shop/StandardPrices.java") } })
local order = names(found, 4)
check("recently opened classes come first among equals", vim.fn.index(order, "StandardPrices") >= 0 and vim.fn.index(order, "StandardPrices") < vim.fn.index(order, "SalePrices"), order)
check("lowercase abbreviations match word starts", (classes("procon", false)[1] or {}).name == "ProductController")
check("letters scattered inside words do not match", #classes("prtlr", false) == 0 or classes("prtlr", false)[1].project == false)
check("camel humps find project classes", classes("ProdCon", false)[1].name == "ProductController")
found = classes("ResponseEntity", false)
check("libraries are searched when the project has no match", found[1] and found[1].name == "ResponseEntity" and found[1].project == false, names(found, 5))
local demoted = vim.iter(found):find(function(x) return x.internal end)
check("non-public library classes come last", demoted and found[#found].internal, names(found, 5))

server.restart()
check("restart is no crash", wait(function() return status.get().state == "ready" end, 20000), status.get())
for _, p in ipairs(vim.api.nvim_get_proc_children(vim.fn.getpid())) do vim.uv.kill(p, "sigkill") end
check("status shows a crash", wait(function() return status.get().text == "stopped" end, 5000), status.get())
for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
