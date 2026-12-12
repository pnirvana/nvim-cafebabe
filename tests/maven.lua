-- Maven compatibility: nvim --clean --headless -l tests/maven.lua mvn <maven home>
--                      nvim --clean --headless -l tests/maven.lua mvnw <version> [only-script|bin|source|script] [variant] [jdk home]
-- variants: noexec (wrapper not marked executable), sub (Maven project below the wrapper), space (path with a space),
-- broken (wrapper without its properties; mvn is used), nomvn (no mvn on the PATH)
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.o.swapfile = false
vim.cmd("filetype plugin on")
local mode, version, kind, variant, jdk = arg[1], arg[2], arg[3] or "only-script", arg[4] or "", arg[5]

local base = vim.uv.fs_realpath(vim.fn.mkdir(vim.fn.tempname(), "p") == 1 and vim.fs.dirname(vim.fn.tempname())) .. (variant == "space" and "/with space" or "")
vim.fn.mkdir(base .. "/repo/.git", "p")
local top = base .. "/repo"
local work = variant == "sub" and top .. "/backend" or top
vim.fn.mkdir(work, "p")
local function sh(cmd, cwd)
  local r = vim.system(cmd, { cwd = cwd, text = true }):wait()
  if r.code ~= 0 then error(table.concat(cmd, " ") .. "\n" .. r.stdout .. r.stderr) end
end
sh({ "cp", "-R", root .. "/testdata/sample/.", work })
for _, d in ipairs(vim.fn.glob(work .. "/**/target", true, true)) do vim.fn.delete(d, "rf") end
if mode == "mvn" then
  vim.env.PATH = version .. "/bin:" .. vim.env.PATH
else
  sh({ "mvn", "-q", "-B", "-N", "org.apache.maven.plugins:maven-wrapper-plugin:3.3.4:wrapper", "-Dmaven=" .. version, "-Dtype=" .. kind }, work)
  if variant == "noexec" then sh({ "chmod", "-x", work .. "/mvnw" }) end
  if variant == "broken" then vim.fn.delete(work .. "/.mvn", "rf") end
  if variant == "sub" then sh({ "mv", work .. "/mvnw", work .. "/.mvn", top }) end
  if variant == "nomvn" then vim.env.PATH = "/usr/bin:/bin:/usr/sbin:/sbin" end
end

local failed = 0
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end
local function wait(f, ms) return vim.wait(ms or 180000, f, 50) end
local notes = {}
vim.notify = function(m) notes[#notes + 1] = m end

require("cafebabe").setup({ jdk = jdk })
vim.cmd.edit(vim.fn.fnameescape(work .. "/app/src/test/groovy/shop/app/CheckoutSpec.groovy"))
local server = require("cafebabe.server")
wait(function() local p = server.projects[work] return p and (p.maven or p.error and p.error ~= vim.NIL) end)
local p = server.projects[work] or {}
check("imported without errors", p.maven and (p.error == nil or p.error == vim.NIL), p.error or notes)
local used = tostring(p.mavenVersion)
check("by the right Maven: " .. used, mode == "mvn" and version:find(used, 1, true) or mode == "mvnw" and (used == version) == (variant ~= "broken"), p.mvn)
check("three modules, all resolved", p.maven and #p.modules == 3 and vim.iter(p.modules):all(function(m) return #(m.problems or {}) == 0 end), p.modules and vim.tbl_map(function(m) return m.problems end, p.modules))
if p.maven then
  check("no errors in the spec", not vim.wait(4000, function() return #vim.diagnostic.get(0, { severity = 1 }) > 0 end), vim.diagnostic.get(0))
  local done
  vim.api.nvim_create_autocmd("User", { pattern = "CafebabeTestDone", callback = function(e) done = e.data end })
  require("cafebabe.test").file()
  check("spec runs", wait(function() return done end, 90000) and done.passed == 3 and done.failed == 1, { done, notes })
  notes = {}
  local maven = require("cafebabe.maven")
  maven.run({ "-q", "test-compile" }, { module = "shop:app", also_make = true })
  local function noted(x) return vim.iter(notes):any(function(n) return n:find(x) end) end
  check("goal runs", wait(function() return noted("finished") or noted("failed") end) and noted("finished"), notes)
end
for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
vim.wait(300)
vim.fn.delete(base, "rf")
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
