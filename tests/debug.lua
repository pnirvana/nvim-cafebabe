-- The debugger window: nvim --clean --headless -l tests/debug.lua <path to nvim-dap>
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

-- A row of a data table
local done
vim.api.nvim_create_autocmd("User", { pattern = "CafebabeTestDone", callback = function(e) done = e.data end })
goto_("checkout.items.size() == count")
local size = row()
require("cafebabe.dap").setup()
require("cafebabe.breakpoints").set({ buf = vim.api.nvim_get_current_buf(), line = size, condition = "count == 2", enabled = true })
goto_("count.times", 2)
require("cafebabe.test").nearest({ debug = true })
check("stops at the condition in the spec", wait(here("CheckoutSpec", size)), { state(), notes })
check("other front ends stay out", intruder == 0)
check("title names feature and row", bar("right"):find("CheckoutSpec › adds #count items › row 2 [count: 2]", 1, true), bar("right"))
check("frames show the feature", text("frames"):find("▸ adds #count items  CheckoutSpec:" .. size, 1, true), text("frames"))
check("variables", text("vars"):find("▸ this = ") and text("vars"):find("count = 2"), text("vars"))
check("value stands in the code", values():find("count = 2"), values())
check("s is left to others", vim.fn.maparg("s", "n") == "")
check("letters are debug keys", vim.fn.maparg("o", "n", false, true).desc == "Debug: Step out")
press("I")
check("I gives the own keys back", vim.fn.maparg("o", "n", false, true).desc == "mine" and vim.fn.maparg("<F8>", "n") ~= "" or false, vim.fn.maparg("o", "n", false, true))
D.letters(true)
goto_("checkout.items.size", 10)
press("K")
local function float() for _, w in ipairs(vim.api.nvim_list_wins()) do if vim.api.nvim_win_get_config(w).relative ~= "" then return w end end end
local function float_text() local w = float() return w and table.concat(vim.api.nvim_buf_get_lines(vim.api.nvim_win_get_buf(w), 0, -1, false), "\n") or "" end
check("K evaluates and unfolds", wait(function() return float_text():find("checkout.items = ArrayList (2)", 1, true) and float_text():find("[1] = Item", 1, true) end, 10000), float_text())
press("q")
vim.wait(50)
check("popup closes", not float())
press("c")
check("test ends", wait(function() return done and not state().session end), { done, notes })
vim.wait(400)
check("panel closes after a test", bar("left") == "", bar("left"))
check("own keys are back", vim.fn.maparg("o", "n", false, true).desc == "mine" and vim.fn.maparg("<F8>", "n") == "")
require("cafebabe.test").close()
dap.clear_breakpoints()

-- A main class
local main = work .. "/app/src/main/java/shop/app/Main.java"
vim.cmd.edit(main)
goto_('checkout.add(Item.builder().name("coffee")')
local first = row()
dap.toggle_breakpoint()
vim.cmd.edit(work .. "/app/src/main/java/shop/app/Checkout.java")
goto_("items.add(item)")
local add = row()
require("cafebabe.breakpoints").set({ buf = vim.api.nvim_get_current_buf(), line = add, logMessage = "adding {item.name}", enabled = true })
vim.cmd.edit(main)
require("cafebabe.build").run({ debug = true, args = {} })
check("main class stops", wait(here("Main.java", first)), { state(), notes })
press("n")
check("n steps over", wait(here("Main.java", first + 1)), { row(), state() })
check("log point goes to the console", text("console"):find("◆ Checkout:" .. add .. "  adding coffee", 1, true), text("console"))
check("console tab marks it", bar("left"):find("Console •", 1, true), bar("left"))
press("n")
press("n")
check("quick presses are not lost", wait(here("Main.java", first + 3)), { row() })
check("values in the code", values():find(first - 1 .. ":checkout = ", 1, true) and values():find("total = 750", 1, true) or values():find("total = 720", 1, true), values())
check("parameters are found", values():find(first - 2 .. ":args = ", 1, true), values())

-- Change a value, watch another
on("right", "total = ")
local E = require("cafebabe.expression")
local ask = E.ask
E.ask = function(_, cb) cb("1 + 1") end
press("e")
check("value changes", wait(function() return text("vars"):find("total = 2", 1, true) end, 10000), { text("vars"), notes })
check("and is marked", wait(function() return values(vim.fn.bufnr(main)):find("total = 2", 1, true) end, 5000), values(vim.fn.bufnr(main)))
E.ask = ask
D.watch("checkout.items.size() * 10")
check("watch", wait(function() return text("vars"):find("▾ Watches\n%s+checkout.items.size%(%) %* 10 = 20") end, 10000), text("vars"))
local shown
E.ask = function(o, cb) shown = o cb("checkout.items.size() * 20") end
on("right", "%* 10 = 20")
press("e")
check("e changes the expression of a watch", wait(function() return text("vars"):find("size%(%) %* 20 = 40") and not text("vars"):find("* 10", 1, true) end, 10000) and shown.default == "checkout.items.size() * 10", { shown, text("vars") })
E.ask = ask
on("right", "checkout = ")
press("<cr>")
check("object unfolds", wait(function() return text("vars"):find("▸ items = ArrayList (2)", 1, true) end, 10000), text("vars"))
on("right", "▸ items")
press("<cr>")
check("list unfolds", wait(function() return text("vars"):find("[0] = Item(name=coffee", 1, true) end, 10000), text("vars"))
on("right", "%[0%] = ")
press("<cr>")
wait(function() return text("vars"):find("discounted = false", 1, true) end, 10000)
on("right", "discounted = false")
E.ask = function(_, cb) cb("true") end
press("e")
check("field of an element changes, the tree stays unfolded", wait(function() return text("vars"):find("        discounted = true", 1, true) end, 10000), { text("vars"), notes })
E.ask = ask

-- Breakpoints: switch off, list, form
vim.api.nvim_set_current_win(vim.fn.win_findbuf(vim.fn.bufnr(main))[1])
press("b")
local B = require("cafebabe.breakpoints")
check("b sets a breakpoint", B.at(vim.api.nvim_get_current_buf(), row()), B.list())
press("B")
vim.api.nvim_buf_set_lines(0, 0, 4, false, { "total > 5", "", "", "no" })
press("<cr>")
local b = B.at(vim.fn.bufnr(main), first + 3)
check("form saves", b and b.condition == "total > 5" and not b.enabled, B.list())
D.show("breakpoints", true)
check("list", text("breakpoints"):find("[ ] Main:" .. first + 3 .. "  if total > 5", 1, true) and text("breakpoints"):find("log adding {item.name}", 1, true) and text("breakpoints"):find("[x] Uncaught exceptions", 1, true), text("breakpoints"))
on("left", "if total > 5")
press("<space>")
check("switched on again", B.at(vim.fn.bufnr(main), first + 3).enabled, B.list())
on("left", "if total > 5")
press("dd")
check("deleted", not B.at(vim.fn.bufnr(main), first + 3), B.list())

-- Into a call and through the frames
D.show("debugger")
vim.api.nvim_set_current_win(vim.fn.win_findbuf(vim.fn.bufnr(main))[1])
press("<F8>")
check("F8 steps over the end", wait(function() return ready() or not state().session end))
press("c")
check("main class ends", wait(function() return not state().session end), state())
vim.wait(100)
check("console stays with the output", bar("left"):find("TabLineSel# Console", 1, true) and bar("left") .. bar("right"), bar("left"))
local term = state().terminal
check("in its terminal", term and wait(function() return table.concat(vim.api.nvim_buf_get_lines(term, 0, -1, false), "\n"):find("Total: 2", 1, true) end, 5000), term and vim.api.nvim_buf_get_lines(term, 0, -1, false))

dap.clear_breakpoints()
vim.api.nvim_set_current_win(vim.fn.win_findbuf(vim.fn.bufnr(main))[1])
goto_("int total = checkout.total()")
dap.toggle_breakpoint()
local total = row()
require("cafebabe.build").run({ debug = true, last = true })
check("runs again", wait(here("Main.java", total)), { state(), notes })
press("i")
check("i steps into", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("Checkout.java", 1, true) end), vim.api.nvim_buf_get_name(0))
check("values are the frame's own", not text("vars"):find("total = ", 1, true), text("vars"))
on("left", "Main.main")
vim.api.nvim_exec_autocmds("CursorMoved", { buffer = vim.api.nvim_get_current_buf() })
local frames_win = vim.api.nvim_get_current_win()
check("walking the frames shows their code and variables", wait(function() return text("vars"):find("checkout = ", 1, true) and #vim.fn.win_findbuf(vim.fn.bufnr(main)) > 0 end, 10000), text("vars"))
check("and keeps the focus", vim.api.nvim_get_current_win() == frames_win)
press("<cr>")
check("enter goes to the code", vim.api.nvim_buf_get_name(0):find("Main.java", 1, true), vim.api.nvim_buf_get_name(0))
press("q")
check("q stops", wait(function() return not state().session end, 10000), state())
D.toggle()
check("window closes", bar("left") == "")
require("cafebabe.build").run({ last = true, debug = false })
check("plain run needs no panel", wait(function() return vim.iter(vim.api.nvim_list_bufs()):any(function(x) return vim.bo[x].buftype == "terminal" and table.concat(vim.api.nvim_buf_get_lines(x, 0, -1, false), "\n"):find("Total: 720") end) end) and bar("left") == "", notes)

-- Stepping into a line with several calls
local steps = work .. "/app/src/main/java/shop/app/Steps.java"
vim.fn.writefile(vim.split([[
package shop.app;

import shop.Item;

public class Steps {
    public static void main(String[] args) {
        Checkout c = new Checkout(items -> 0);
        c.add(Item.builder().name("tea").cents(300).discounted(true).build());
        int r = outer(inner(inner(1)), c.total());
        System.out.println(r);
    }

    static int inner(int n) {
        return n + 1;
    }

    static int outer(int a, int b) {
        return a + b;
    }
}]], "\n"), steps)
vim.api.nvim_set_current_win(require("cafebabe.ui").code_window())
vim.cmd.edit(steps)
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end)
server.request("cafebabe/rescan", vim.empty_dict())
vim.wait(1000)
goto_("c.add(")
dap.toggle_breakpoint()
require("cafebabe.build").run({ debug = true, args = {} })
check("console says that nothing was printed", wait(here("Steps.java", 8)) and not table.concat(vim.api.nvim_buf_get_lines(state().terminal, 0, -1, false), "\n"):find("%S"), notes)
local select, offered, pick = vim.ui.select, nil, nil
vim.ui.select = function(items, o, cb) offered = vim.tbl_map(o.format_item, items) cb(items[pick]) end
pick = 2
press("i")
check("calls that Lombok generated are offered", wait(function() return offered end, 5000) and vim.deep_equal(offered, { "Item.builder()", "ItemBuilder.name(String)", "ItemBuilder.cents(int)", "ItemBuilder.discounted(boolean)", "ItemBuilder.build()", "Checkout.add(Item)" }), offered)
check("and lead to their field", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("Item.java", 1, true) and vim.api.nvim_get_current_line():find("String name;", 1, true) end, 15000), { vim.api.nvim_buf_get_name(0), row(), notes })
check("with the argument", wait(function() return text("vars"):find('"tea"', 1, true) end, 5000), text("vars"))
press("o")
wait(here("Steps.java", 8))
offered, pick = nil, 4
press("i")
check("only what has not run yet is offered again", wait(function() return offered end, 5000) and vim.deep_equal(offered, { "ItemBuilder.cents(int)", "ItemBuilder.discounted(boolean)", "ItemBuilder.build()", "Checkout.add(Item)" }), offered)
check("last call of the chain", wait(here("Checkout.java", add), 15000), { vim.api.nvim_buf_get_name(0), row(), notes })
press("o")
if wait(here("Steps.java", 8), 3000) then press("n") end
offered = nil
check("out and on", wait(here("Steps.java", 9)), { row() })
offered, pick = nil, nil
press("i")
wait(function() return offered end, 5000)
vim.wait(300)
check("choosing nothing stays", ready() and row() == 9, state())
offered, pick = nil, 2
press("i")
check("several calls are offered in their order", wait(function() return offered end, 5000) and vim.deep_equal(offered, { "Steps.inner(int)", "Steps.inner(int)", "Checkout.total()", "Steps.outer(int, int)" }), offered)
check("second call of the same method", wait(here("Steps.java", 14), 10000) and text("vars"):find("n = 2", 1, true), { row(), text("vars") })
press("o")
wait(here("Steps.java", 9))
pick = 2
press("i")
check("last call", wait(here("Steps.java", 18), 10000), { row() })
press("o")
wait(here("Steps.java", 9))
press("n")
wait(here("Steps.java", 10))
offered = nil
press("i")
check("into the JDK", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("PrintStream.java", 1, true) end, 15000) and not offered, { vim.api.nvim_buf_get_name(0), row(), offered, notes })
check("at the method", vim.api.nvim_buf_get_lines(0, row() - 4, row(), false) and table.concat(vim.api.nvim_buf_get_lines(0, math.max(0, row() - 4), row(), false), "\n"):find("println(int x)", 1, true), vim.api.nvim_get_current_line())
check("its frame is readable", text("vars"):find("this = ", 1, true), text("vars"))
local at = row()
press("n")
check("stepping on inside the JDK", wait(function() return ready() and row() ~= at end, 10000) and vim.api.nvim_buf_get_name(0):find("PrintStream.java", 1, true), { vim.api.nvim_buf_get_name(0), row() })
press("o")
check("and out of it", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("Steps.java", 1, true) end, 10000), { vim.api.nvim_buf_get_name(0), row() })
vim.ui.select = select
D.stop()
wait(function() return not state().session end, 10000)
dap.clear_breakpoints()
vim.cmd.edit(spec)
goto_("def total = checkout.total()")
dap.toggle_breakpoint()
require("cafebabe.test").nearest({ debug = true })
wait(here("CheckoutSpec", row()))
press("i")
check("into from Groovy", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("Checkout.java", 1, true) end, 15000), { vim.api.nvim_buf_get_name(0), row(), notes })
D.stop()
wait(function() return not state().session end, 10000)
dap.clear_breakpoints()
-- JDK code that is in the way, and the way back from the JDK into a lambda
local jdk_java = work .. "/app/src/main/java/shop/app/Jdk.java"
vim.fn.writefile(vim.split([[
package shop.app;

public class Jdk {
    public static void main(String[] args) {
        Object late = new java.util.concurrent.ConcurrentLinkedDeque<String>();
        Late own = new Late(3);
        java.util.List<Integer> all = new java.util.ArrayList<>(java.util.List.of(1, 2));
        all.forEach(x ->
            System.out.println(x + own.n));
    }

    static class Late {
        final Integer n;

        Late(Integer n) {
            this.n = n;
        }
    }
}]], "\n"), jdk_java)
vim.api.nvim_set_current_win(require("cafebabe.ui").code_window())
vim.cmd.edit(jdk_java)
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end)
server.request("cafebabe/rescan", vim.empty_dict())
vim.wait(1000)
goto_("Object late")
dap.toggle_breakpoint()
require("cafebabe.build").run({ debug = true, args = {} })
check("stops before a class that is not loaded", wait(here("Jdk.java", 5), 30000), notes)
press("i")
check("into its constructor, not the class loader", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("ConcurrentLinkedDeque.java", 1, true) end, 15000), { vim.api.nvim_buf_get_name(0), row() })
press("o")
wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("Jdk.java", 1, true) end, 10000)
if row() == 5 then press("n") end
wait(here("Jdk.java", 6))
press("i")
check("own constructor, not the boxing of its argument", wait(here("Jdk.java", 15), 15000), { vim.api.nvim_buf_get_name(0), row() })
press("o")
wait(here("Jdk.java", 6))
for _ = 1, 3 do if row() ~= 8 then local r = row() press("n") wait(function() return ready() and row() ~= r end) end end
press("i")
check("into forEach", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("ArrayList.java", 1, true) end, 15000), { vim.api.nvim_buf_get_name(0), row() })
vim.ui.select = function(items, _, cb) cb(items[#items]) end
for _ = 1, 12 do
  if vim.api.nvim_buf_get_name(0):find("Jdk.java", 1, true) then break end
  local r, stop = row(), state().stop
  press(vim.api.nvim_get_current_line():find("accept(", 1, true) and "i" or "n")
  wait(function() return ready() and (state().stop ~= stop or row() ~= r) end, 10000)
end
vim.ui.select = select
check("from the JDK into the lambda", here("Jdk.java", 9)(), { vim.api.nvim_buf_get_name(0), row() })
D.stop()
wait(function() return not state().session end, 10000)
dap.clear_breakpoints()
local jdk_spec = work .. "/app/src/test/groovy/shop/app/JdkSpec.groovy"
vim.fn.writefile(vim.split([[
package shop.app

import spock.lang.Specification

class JdkSpec extends Specification {
    def "calls the JDK"() {
        given:
        List<String> names = new ArrayList<>()
        when:
        names.add("tea")
        names.add("x".concat("milk"))
        then:
        names.size() == 2
    }
}]], "\n"), jdk_spec)
vim.api.nvim_set_current_win(require("cafebabe.ui").code_window())
vim.cmd.edit(jdk_spec)
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end)
server.request("cafebabe/rescan", vim.empty_dict())
vim.wait(1000)
goto_('names.add("tea")')
dap.toggle_breakpoint()
require("cafebabe.test").nearest({ debug = true })
check("stops before a JDK call in Groovy", wait(here("JdkSpec", 10), 30000), { vim.api.nvim_buf_get_name(0), row(), notes })
press("i")
check("into the JDK from Groovy", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("ArrayList.java", 1, true) end, 15000), { vim.api.nvim_buf_get_name(0), row(), notes })
press("o")
check("and back", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("JdkSpec", 1, true) end, 10000), { vim.api.nvim_buf_get_name(0), row() })
if row() == 10 then press("n") wait(here("JdkSpec", 11)) end
offered, pick = nil, 1
vim.ui.select = function(items, o, cb) offered = vim.tbl_map(o.format_item, items) cb(items[pick]) end
press("i")
check("chosen JDK call from Groovy", wait(function() return ready() and vim.api.nvim_buf_get_name(0):find("String.java", 1, true) end, 15000), { vim.api.nvim_buf_get_name(0), row(), offered, notes })
vim.ui.select = select
D.stop()
wait(function() return not state().session end, 10000)
vim.wait(500)
require("cafebabe.test").close()
dap.clear_breakpoints()

-- An exception nobody catches, and a frame run again
local boom = work .. "/app/src/main/java/shop/app/Boom.java"
vim.fn.writefile(vim.split([[
package shop.app;

public class Boom {
    public static void main(String[] args) {
        fail(args.length);
    }

    static void fail(int n) {
        n++;
        throw new IllegalStateException("no " + n);
    }
}]], "\n"), boom)
vim.api.nvim_set_current_win(require("cafebabe.ui").code_window())
vim.cmd.edit(boom)
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end)
server.request("cafebabe/rescan", vim.empty_dict())
vim.wait(1000)
require("cafebabe.build").run({ debug = true, args = {} })
check("stops at an uncaught exception", wait(here("Boom.java", 10)) and bar("right"):find("IllegalStateException", 1, true), { state(), bar("right"), notes })
check("which is a variable", text("vars"):find("exception = ", 1, true), text("vars"))
on("left", "Boom.fail")
press("R")
check("R runs the frame again", wait(here("Boom.java", 9), 10000) and not bar("right"):find("IllegalState", 1, true), { row(), bar("right"), notes })
D.stop()
check("ends", wait(function() return not state().session end, 10000))

-- Pausing inside the JDK, and only leaving a program that was attached to
local slow = work .. "/app/src/main/java/shop/app/Slow.java"
vim.fn.writefile(vim.split([[
package shop.app;

public class Slow {
    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 1000; i++) {
            System.out.println("tick " + i);
            Thread.sleep(100);
        }
    }
}]], "\n"), slow)
vim.api.nvim_set_current_win(require("cafebabe.ui").code_window())
vim.cmd.edit(slow)
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) > 0 end)
server.request("cafebabe/rescan", vim.empty_dict())
vim.wait(1000)
notes = {}
require("cafebabe.build").run({ debug = true, args = {} })
check("program runs with the console in front", wait(function()
  local t = state().terminal
  return state().session and t and vim.api.nvim_buf_is_valid(t) and table.concat(vim.api.nvim_buf_get_lines(t, 0, -1, false), "\n"):find("tick 3")
end) and bar("left"):find("TabLineSel# Console", 1, true), { notes, bar("left") })
D.pause()
check("pause shows the own code", wait(function() return ready() and vim.api.nvim_buf_get_name(0) == slow and text("vars"):find("i = %d") end, 10000), { vim.api.nvim_buf_get_name(0), text("frames"), text("vars"), notes })
check("without complaints", #notes == 0, notes)
press("c")
check("running again brings the console back", wait(function() return not state().paused and bar("left"):find("TabLineSel# Console", 1, true) end, 5000), bar("left"))
check("no values are left in the code", values() == "", values())
D.stop()
check("stop ends it", wait(function() return not state().session end, 10000))

local out = {}
local job = vim.fn.jobstart({ "java", "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0", "-cp", work .. "/app/target/classes", "shop.app.Slow" },
  { on_stdout = function(_, d) vim.list_extend(out, d) end })
wait(function() return table.concat(out, "\n"):find("tick 1") end)
local port = tonumber(table.concat(out, "\n"):match("address: (%d+)"))
goto_("Thread.sleep")
dap.toggle_breakpoint()
require("cafebabe.dap").attach(port)
check("attached program stops", wait(here("Slow.java", 7), 15000), { state(), notes })
D.stop()
wait(function() return not state().session end, 10000)
local n = #out
check("and goes on when left", wait(function() return #out > n + 3 end, 5000) and vim.fn.jobwait({ job }, 0)[1] == -1)
vim.fn.jobstop(job)
dap.clear_breakpoints()

for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
vim.fn.delete(work, "rf")
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
