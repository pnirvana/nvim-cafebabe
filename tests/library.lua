-- Files of dependencies: nvim --clean --headless -l tests/library.lua
-- Uses an empty Maven repository of its own, so it downloads a few megabytes.
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.o.swapfile = false
vim.o.hidden = true
vim.cmd("filetype plugin on")
local tmp = vim.fn.tempname()
vim.fn.mkdir(tmp, "p")
tmp = vim.uv.fs_realpath(tmp)
vim.env.XDG_CACHE_HOME = tmp .. "/cache"

local notes, failed = {}, 0
vim.notify = function(m) notes[#notes + 1] = m end
vim.notify_once = vim.notify
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end
local function wait(f, ms) return vim.wait(ms or 120000, f, 50) end
local function goto_(text, offset)
  local pos = vim.fn.searchpos("\\V" .. text, "cw")
  vim.api.nvim_win_set_cursor(0, { pos[1], pos[2] - 1 + (offset or 0) })
end
local function name() return vim.api.nvim_buf_get_name(0) end
local function write(path, text) vim.fn.mkdir(vim.fs.dirname(path), "p") vim.fn.writefile(vim.split(text, "\n"), path) end
local function noted(text) return function() return vim.iter(notes):any(function(n) return n:find(text, 1, true) end) end end

require("cafebabe").setup({})
local server = require("cafebabe.server")

-- A library without sources, installed only locally.
local repo = tmp .. "/repo"
local lib = repo .. "/com/example/own/1"
write(tmp .. "/own/com/example/Own.java", "package com.example; public class Own { public static int twice(int i) { return 2 * i; } }")
local jdk = server.java_home()
vim.fn.mkdir(lib, "p")
vim.fn.system({ jdk .. "/bin/javac", "--release", "17", "-d", tmp .. "/own/out", tmp .. "/own/com/example/Own.java" })
vim.fn.system({ jdk .. "/bin/jar", "cf", lib .. "/own-1.jar", "-C", tmp .. "/own/out", "." })
write(lib .. "/own-1.pom", "<project><modelVersion>4.0.0</modelVersion><groupId>com.example</groupId><artifactId>own</artifactId><version>1</version></project>")

local function project(id)
  local dir = tmp .. "/" .. id
  write(dir .. "/.mvn/maven.config", "-Dmaven.repo.local=" .. repo)
  write(dir .. "/pom.xml", ([[
<project>
  <modelVersion>4.0.0</modelVersion>
  <groupId>x</groupId><artifactId>%s</artifactId><version>1</version>
  <properties><maven.compiler.release>17</maven.compiler.release></properties>
  <dependencies>
    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>2.0.17</version></dependency>
    <dependency><groupId>com.example</groupId><artifactId>own</artifactId><version>1</version></dependency>
  </dependencies>
</project>]]):format(id))
  local file = ("%s/src/main/java/%s/Use.java"):format(dir, id)
  write(file, ([[
package %s;

import com.example.Own;
import org.slf4j.LoggerFactory;

class Use {
    Object log = LoggerFactory.getLogger("%s");
    int two = Own.twice(1);
}]]):format(id, id))
  return dir, file
end
local one, first = project("one")
local two, second = project("two")

local function open(file, dir)
  vim.cmd.edit(file)
  return wait(function() return server.projects[dir] and server.projects[dir].maven and #vim.lsp.get_clients({ name = "cafebabe", bufnr = 0 }) > 0 end, 300000)
end
--- Files with references to what is under the cursor.
local function references()
  local out = {}
  local params = vim.lsp.util.make_position_params(0, "utf-16")
  params.context = { includeDeclaration = false }
  for _, r in pairs(vim.lsp.buf_request_sync(0, "textDocument/references", params, 60000) or {}) do
    for _, l in ipairs(r.result or {}) do out[vim.uri_to_fname(l.uri)] = true end
  end
  return out
end

check("two projects", open(first, one) and open(second, two), vim.fn.readfile(server.log))
goto_("getLogger", 2)
vim.lsp.buf.definition()
check("library opens decompiled at first", wait(function() return name():find("slf4j-api-2.0.17-decompiled/org/slf4j/LoggerFactory.java", 1, true) end), name())
local before = vim.fn.expand("<cword>")
check("and changes to its source", wait(function() return name():find("slf4j-api-2.0.17/org/slf4j/LoggerFactory.java", 1, true) end, 300000), { name(), notes, vim.fn.readfile(server.log) })
check("at the same method", vim.api.nvim_get_current_line():find("Logger getLogger(String name)", 1, true) and before == vim.fn.expand("<cword>"), { before, vim.api.nvim_get_current_line() })
check("which is read-only", not vim.bo.modifiable)
check("decompiled buffer is gone", not vim.iter(vim.api.nvim_list_bufs()):any(function(b) return vim.api.nvim_buf_get_name(b):find("decompiled") end))
wait(function() return #vim.lsp.get_clients({ bufnr = 0 }) == 1 end, 5000)
local r = references()
check("references from the library lead to the project it was opened from", r[second] and not r[first], r)
local source = name()

vim.cmd.edit(first)
vim.cmd.edit(source)
goto_("Logger getLogger(String name)", 8)
r = references()
check("and to the other one after coming from there", r[first] and not r[second], r)

vim.cmd.edit(second)
vim.api.nvim_buf_delete(vim.fn.bufnr(source), { force = true })
goto_("getLogger", 2)
r = references()
check("references after closing a library file", r[second], r)
goto_("twice", 2)
vim.lsp.buf.definition()
check("library without sources", wait(function() return name():find("own-1-decompiled/com/example/Own.java", 1, true) end), name())
check("says that there are none", wait(noted("No sources found for own 1"), 300000), notes)
local imported = server.projects[two]
vim.cmd("Cafebabe reload")
wait(function() return server.projects[two] ~= imported and server.projects[two].maven end)
r = references()
check("references from decompiled code after a Maven import", r[second], r)
local titles = {}
vim.lsp.buf.code_action({ apply = true, filter = function(a) titles[#titles + 1] = a.title return a.title:find("^Download sources of own 1") end })
notes = {}
check("sources can be asked for again", wait(noted("No sources found for own 1"), 300000), { titles, notes })

-- A library file that was not reached by navigation, as in a restored session.
server.restart()
wait(function() return false end, 3000)
check("works after a restart", wait(function() local c = server.client(0) return c and c.config.root_dir == two and #vim.lsp.get_clients({ bufnr = 0 }) == 1 and references()[second] end, 120000), vim.lsp.get_clients({ bufnr = 0 }))

for _, c in ipairs(vim.lsp.get_clients()) do c:stop(true) end
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
