-- Specifications that inherit from others: nvim --clean --headless -l tests/inheritance.lua <path to nvim-dap>
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.opt.rtp:append(arg[1])
vim.o.swapfile = false
vim.o.hidden = true
vim.o.columns, vim.o.lines = 170, 60
vim.cmd("filetype plugin on | syntax on")

local work = vim.uv.fs_realpath(vim.fn.mkdir(vim.fn.tempname(), "p") == 1 and vim.fs.dirname(vim.fn.tempname())) .. "/sample"
vim.fn.system({ "cp", "-R", root .. "/testdata/sample", work })
for _, d in ipairs(vim.fn.glob(work .. "/**/target", true, true)) do vim.fn.delete(d, "rf") end

local notes, failed = {}, 0
vim.notify = function(m) notes[#notes + 1] = m end
vim.notify_once = vim.notify
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end
local function wait(f, ms) return vim.wait(ms or 60000, f, 20) end
local function goto_(text, offset)
  local pos = vim.fn.searchpos("\\V" .. text, "cw")
  vim.api.nvim_win_set_cursor(0, { pos[1], pos[2] - 1 + (offset or 0) })
end
local function press(keys) vim.api.nvim_feedkeys(vim.keycode(keys), "x", false) end

require("cafebabe").setup()
local dap = require("dap")
local D = require("cafebabe.debugger")
local intruder = 0
dap.listeners.after.event_initialized.dapui_config = function() intruder = intruder + 1 end
local function text(which)
  local _, buf = D.state()
  return buf[which] and table.concat(vim.api.nvim_buf_get_lines(buf[which], 0, -1, false), "\n") or ""
end
local function state() return (D.state()) end
local function ready() local s = state() return s.paused and s.roots and not s.stepping end
local function bar(side) local _, _, win = D.state() return win[side] and vim.api.nvim_win_is_valid(win[side]) and vim.wo[win[side]].winbar or "" end
local function row() return vim.api.nvim_win_get_cursor(0)[1] end
local function here(name, line) return function() return ready() and vim.api.nvim_buf_get_name(0):find(name, 1, true) and row() == line end end
local function on(side, pattern) -- cursor onto a line of the panel
  local _, _, win = D.state()
  vim.api.nvim_set_current_win(win[side])
  for i, l in ipairs(vim.api.nvim_buf_get_lines(0, 0, -1, false)) do if l:find(pattern) then vim.api.nvim_win_set_cursor(0, { i, 2 }) return true end end
end
local function values(b)
  local out = {}
  local ns = vim.api.nvim_get_namespaces()["cafebabe.debugger.values"]
  for _, m in ipairs(vim.api.nvim_buf_get_extmarks(b or 0, ns, 0, -1, { details = true })) do
    out[#out + 1] = m[2] + 1 .. ":" .. vim.trim(table.concat(vim.tbl_map(function(c) return c[1] end, m[4].virt_text)))
  end
  return table.concat(out, "\n")
end

local spec = work .. "/app/src/test/groovy/shop/app/CheckoutSpec.groovy"
vim.cmd.edit(spec)
local server = require("cafebabe.server")
check("project is imported", wait(function() return server.projects[work] and server.projects[work].maven end), notes)
vim.wait(300)
vim.keymap.set("n", "o", "oX", { buffer = 0, desc = "mine" })

local done
vim.api.nvim_create_autocmd("User", { pattern = "CafebabeTestDone", callback = function(e) done = e.data end })
require("cafebabe.dap").setup()
-- Specifications that inherit from others, also across modules of packages
local dir = work .. "/app/src/test/groovy/shop/app/"
local function put(name, body) vim.fn.writefile(vim.split(body, "\n"), dir .. name .. ".groovy") end
put("BaseSpec", [[
package shop.app

import shop.StandardPriceService
import spock.lang.Shared
import spock.lang.Specification

abstract class BaseSpec extends Specification {
    @Shared String shared = "from base"
    protected Checkout checkout
    private int secret = 7

    def setupSpec() {
        shared = "set up"
    }

    def setup() {
        checkout = new Checkout(new StandardPriceService())
    }

    def "inherited feature #n"() {
        given:
        def base = secret + n
        expect:
        base == twice(n) - n + 7
        where:
        n << [1, 2]
    }

    protected int twice(int x) {
        def list = [x, x].collect { it + 0 }
        return list.sum() as int
    }

    abstract String kind()
}]])
put("MiddleSpec", [[
package shop.app

abstract class MiddleSpec extends BaseSpec {
    String kind() { "middle" }

    def "feature in the middle"() {
        expect:
        kind() != null
    }
}]])
put("LeafSpec", [[
package shop.app

class LeafSpec extends MiddleSpec {
    def own = 3

    def setup() {
        own = 4
    }

    @Override
    String kind() {
        def up = super.kind()
        return "leaf of " + up
    }

    def "own feature"() {
        when:
        def t = twice(own)
        then:
        t == 8
        kind() == "leaf of middle"
        checkout.total() == 0
    }
}]])
put("EmptyLeafSpec", [[
package shop.app

class EmptyLeafSpec extends MiddleSpec {
}]])
vim.api.nvim_set_current_win(require("cafebabe.ui").code_window())
local function open(name)
  vim.api.nvim_set_current_win(require("cafebabe.ui").code_window())
  vim.cmd.edit(dir .. name .. ".groovy")
  wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end)
end
open("LeafSpec")
server.request("cafebabe/rescan", vim.empty_dict())
vim.wait(1500)
local B = require("cafebabe.breakpoints")
local T = require("cafebabe.test")
local function bp(name, pat) open(name) goto_(pat) B.set({ buf = vim.api.nvim_get_current_buf(), line = row(), enabled = true }) return row() end
local function info() return { vim.fn.fnamemodify(vim.api.nvim_buf_get_name(0), ":t"), row(), bar("right"), text("frames"), text("vars"), notes } end
local function eval(e) local r
  local s, st = state().session, state()
  s:evaluate({ expression = e, frameId = s.current_frame.id, context = "repl" }, function(err, x) r = err and ("ERR " .. tostring(err.message or vim.inspect(err))) or x.result end)
  wait(function() return r end, 10000) return r end
local function fin() D.stop() wait(function() return not state().session end, 10000) dap.clear_breakpoints() vim.wait(300) notes = {} end

local s1, s2 = bp("BaseSpec", "checkout = new Checkout"), nil
local tw = bp("BaseSpec", "def list = ")
open("LeafSpec") goto_("def t = twice")
local tl = row() B.set({ buf = vim.api.nvim_get_current_buf(), line = tl, enabled = true })
T.nearest({ debug = true })
check("setup of the base", wait(here("BaseSpec", s1)), info())
press("c")
check("own feature", wait(here("LeafSpec", tl)), info())
check("inherited field values", eval("shared") == '"set up"' or eval("shared") == "set up", eval("shared"))
check("members of both classes", eval("own") == "4" and eval("kind()") == '"leaf of middle"' and eval("twice(5)") == "10", { eval("own"), eval("kind()"), eval("twice(5)") })
press("i")
check("i into the inherited method", wait(here("BaseSpec", tw)), info())
check("private field of the base", eval("secret") == "7", eval("secret"))
B.remove({ buf = vim.api.nvim_get_current_buf(), line = tw })
press("o") wait(function() return ready() end) vim.wait(500)
check("back in leaf", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("LeafSpec", 1, true) end, 10000), info())
for _ = 1, 8 do
  if vim.api.nvim_get_current_line():find("kind() ==", 1, true) then break end
  local r = row() press("n") wait(function() return ready() and row() ~= r end, 8000)
end
check("n reaches condition", vim.api.nvim_get_current_line():find("kind() ==", 1, true), info())
press("i")
check("into override", wait(function() return ready() and vim.api.nvim_get_current_line():find("super.kind", 1, true) end, 10000), info())
press("i")
check("into super", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("MiddleSpec", 1, true) end, 10000), info())
fin()

-- an inherited feature, from the base file
local f = bp("BaseSpec", "base == twice")
done = nil
local offered
vim.ui.select = function(items, o, cb) offered = vim.tbl_map(o.format_item, items) cb(items[3]) end
T.nearest({ debug = true })
wait(function() return offered end, 10000)
check("asks which class runs it", vim.deep_equal(offered, { "All 2 classes", "EmptyLeafSpec", "LeafSpec" }), offered)
check("inherited feature from the base file", wait(here("BaseSpec", f), 20000), { info(), done })
press("i") wait(function() return ready() end) vim.wait(800)
check("i from inherited feature into twice", vim.api.nvim_get_current_line():find("def list"), info())
if state().session then fin() end
f = bp("BaseSpec", "base == twice")
done = nil
open("LeafSpec") vim.api.nvim_win_set_cursor(0, { 3, 0 })
T.file({ debug = true })
check("inherited feature through the leaf's file", wait(here("BaseSpec", f), 20000), { info(), done })
if state().session then fin() end
f = bp("BaseSpec", "base == twice")
open("EmptyLeafSpec") vim.api.nvim_win_set_cursor(0, { 3, 0 })
T.nearest({ debug = true })
check("leaf without own features", wait(here("BaseSpec", f), 20000), info())
if state().session then fin() end
vim.ui.select = function(items, _, cb) cb(items[1]) end
open("BaseSpec")
goto_("base == twice")
done = nil
T.nearest()
check("runs in all classes", wait(function() return done end, 30000) and done.failed == 0 and done.passed >= 4, { done, notes })
local function sign()
  for _, m in ipairs(vim.api.nvim_buf_get_extmarks(0, vim.api.nvim_get_namespaces()["cafebabe.test.signs"], 0, -1, { details = true })) do
    if vim.api.nvim_buf_get_lines(0, m[2], m[2] + 1, false)[1]:find("inherited feature", 1, true) then return m[4].sign_hl_group end
  end
end
check("result stands at the inherited feature", wait(function() return sign() == "CafebabePassed" end, 3000), sign())
vim.api.nvim_buf_set_lines(0, row() - 1, row(), false, { "        base == twice(n) - n + (kind() == 'middle' ? 8 : 7)" })
done = nil
T.nearest()
check("fails in one of the classes", wait(function() return done end, 30000) and done.failed > 0 and done.passed > 0, { done, notes })
check("which marks the feature", wait(function() return sign() == "CafebabeFailed" end, 3000), sign())
local at = vim.fn.bufnr(dir .. "BaseSpec.groovy")
check("and its line in the base", wait(function() local d = vim.diagnostic.get(at, { severity = 1 }) return d[1] and d[1].lnum == 23 end, 5000), vim.diagnostic.get(at))

io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
vim.cmd(failed == 0 and "qa!" or "cq!")
