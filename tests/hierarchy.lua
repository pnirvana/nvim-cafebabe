-- The hierarchy window on testdata/hierarchy: nvim --clean --headless -l tests/hierarchy.lua
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.g.mapleader = " "
vim.o.swapfile, vim.o.hidden = false, true
vim.o.columns, vim.o.lines = 170, 50
vim.cmd("filetype plugin on")

local work = vim.uv.fs_realpath(vim.fs.dirname(vim.fn.tempname())) .. "/hierarchy"
vim.fn.system({ "cp", "-R", root .. "/testdata/hierarchy", work })
local notes, failed = {}, 0
vim.notify = function(m) notes[#notes + 1] = m end
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end
local function wait(f, ms) return vim.wait(ms or 20000, f, 20) end
local function press(keys) vim.api.nvim_feedkeys(vim.keycode(keys), "mx", false) end

require("cafebabe").setup({ keymaps = true })
local server, H = require("cafebabe.server"), require("cafebabe.hierarchy")
local function edit(file, text)
  vim.cmd.edit(work .. "/src/" .. file)
  vim.fn.cursor(1, 1)
  vim.fn.search("\\V" .. text, "cW")
end
local function lines() local b = H.state().buf return b and vim.api.nvim_buf_get_lines(b, 0, -1, false) or {} end
local function has(...)
  local all = table.concat(lines(), "\n")
  for _, x in ipairs({ ... }) do if not all:find(x, 1, true) then return false end end
  return true
end
local function on(text) vim.fn.cursor(1, 1) return vim.fn.search("\\V" .. text, "cW") > 0 end
local function close() if not H.state().buf then return end local w = vim.fn.win_findbuf(H.state().buf)[1] if w then vim.api.nvim_win_close(w, true) end end
local function bar() return vim.wo[vim.fn.win_findbuf(H.state().buf)[1]].winbar end
--- Opens the window and waits until its first level is there.
local function hierarchy(key)
  close()
  H.state().root = nil
  wait(function() return vim.fn.maparg("<leader>" .. key, "n") ~= "" end)
  press("<leader>" .. key)
  wait(function() local r = H.state().root return vim.bo.filetype == "cafebabe-hierarchy" and r and r.children end)
end
local function file() return vim.fs.basename(vim.api.nvim_buf_get_name(0)) end

edit("main/java/h/Service.java", "store(String")
check("imported", wait(function() return server.projects[work] and server.projects[work].maven end, 90000), notes)
wait(function() return vim.fn.maparg("<leader>jc", "n") ~= "" end)

hierarchy("jc")
check("callers, also from Spock", wait(function() return has("store(String)", "all(List)  Service  h  ×2", "stores things", "helper()") end), lines())
check("the cursor is in the window", vim.bo.filetype == "cafebabe-hierarchy", vim.bo.filetype)
check("tests come last", lines()[2]:find("all", 1, true) ~= nil, lines())
on("helper()")
press("l")
check("unfolds further", wait(function() local _, n = table.concat(lines(), "\n"):gsub("stores things", "") return n == 2 end), lines())
press("h")
check("and folds", #lines() == 4, lines())
press("t")
check("without tests", #lines() == 2 and bar():find("without tests") ~= nil, lines())
press("t")
on("all(List)")
press("p")
check("p shows a call and stays", vim.bo.filetype == "cafebabe-hierarchy" and bar():find("call 1 of 2") ~= nil, bar())
press("<cr>")
check("enter goes to the call", file() == "Service.java" and vim.fn.expand("<cword>") == "store" and vim.fn.line(".") == 9, { file(), vim.fn.line("."), vim.fn.expand("<cword>") })

edit("main/java/h/Service.java", "store(String")
hierarchy("jc")
wait(function() return has("helper()") end)
press("s")
check("s shows what it calls", wait(function() return has("save(String)  Repo  h  ×2", "make()") end), lines())
on("save(String)")
press("l")
check("an interface leads to what implements it", wait(function() return has("↳ save(String)  DbRepo") end), lines())
on("↳ save")
press("l")
check("and on", wait(function() return has("log(String)") end), lines())
press("b")
check("b starts from an entry", wait(function() return lines()[1]:find("save(String)  DbRepo", 1, true) and has("log(String)") end), lines())
press("<bs>")
check("backspace goes back", wait(function() return lines()[1]:find("store(String)", 1, true) end), lines())
close()

edit("main/java/h/Service.java", "forEach")
hierarchy("jc")
check("callers of a JDK method", wait(function() return has("forEach(Consumer)  Iterable  java.lang", "all(List)") end), lines())
press("s")
check("and what it calls", wait(function() return has("accept(T)") or has("requireNonNull") end), lines())
close()

edit("main/java/h/Loop.java", "down(")
hierarchy("jc")
check("recursion ends", wait(function() return has("↻ see above") end), lines())
close()

edit("main/java/h/Repo.java", "Repo")
hierarchy("jC")
check("subtypes", wait(function() return has("DbRepo  h") end), lines())
on("DbRepo")
press("l")
check("of these too", wait(function() return has("CachedRepo") end), lines())
close()
edit("main/java/h/CachedRepo.java", "CachedRepo")
hierarchy("jC")
check("supertypes when there are no subtypes", wait(function() return has("DbRepo  h") and bar():find("CafebabeTitle#Supertypes") end), lines())
on("DbRepo  h")
press("l")
check("up to the interface", wait(function() return has("Repo  h", "      ") and #lines() == 3 end), lines())
press("<cr>")
check("enter opens the type", file() == "DbRepo.java", file())
close()

edit("main/java/h/Service.java", "make() {")
hierarchy("jc")
wait(function() return has("first  Service") end)
local code = vim.fn.bufnr(work .. "/src/main/java/h/Service.java")
vim.api.nvim_buf_set_lines(code, 2, 2, false, { "", "" })
vim.wait(300)
local old = H.state().root
press("R")
wait(function() return H.state().root ~= old and H.state().root.children end)
on("first  Service")
press("<cr>")
check("after an edit R reads it again", vim.fn.expand("<cword>") == "make" and vim.fn.getline("."):find("first", 1, true) ~= nil, { vim.fn.getline("."), vim.fn.expand("<cword>") })
check("without complaints", #vim.tbl_filter(function(m) return not m:find("ources") end, notes) == 0, notes)

for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
vim.wait(300)
vim.fn.delete(work, "rf")
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
