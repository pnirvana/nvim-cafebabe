-- The server without the plugin, as another editor would use it: nvim --clean --headless -l tests/standalone.lua
-- Runs bin/cafebabe-lsp with Neovim's own LSP client; the project is not imported yet when the first request comes.
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.o.swapfile = false
local work = vim.uv.fs_realpath(vim.fs.dirname(vim.fn.tempname())) .. "/standalone-" .. vim.uv.hrtime()
vim.fn.system({ "cp", "-R", root .. "/testdata/hierarchy", work })
local failed, notes = 0, {}
local function check(name, ok, detail)
  if not ok then failed = failed + 1 end
  io.stdout:write((ok and "ok    " or "FAIL  ") .. name .. (ok and "" or "   " .. vim.inspect(detail)) .. "\n")
end

local project
vim.cmd.edit(work .. "/src/test/groovy/h/ServiceSpec.groovy")
local id = vim.lsp.start({
  name = "standalone", cmd = { root .. "/bin/cafebabe-lsp" }, root_dir = work,
  init_options = { cache = vim.fn.tempname() }, -- nothing imported before
  handlers = {
    ["cafebabe/project"] = function(_, p) project = p end,
    ["window/showMessage"] = function(_, m) notes[#notes + 1] = m.message end,
  },
})
local client = assert(vim.lsp.get_client_by_id(id))
vim.wait(30000, function() return client.initialized end)
check("starts", client.initialized and client.server_capabilities.callHierarchyProvider, client.server_capabilities)

local function at(text)
  vim.fn.cursor(1, 1)
  vim.fn.search("\\V" .. text, "cW")
  return vim.lsp.util.make_position_params(0, "utf-16")
end
local r = client:request_sync("textDocument/definition", at("store("), 120000)
check("the first request waits for the import", project and r and r.result and r.result[1] and r.result[1].uri:match("Service%.java$"), { project = project ~= nil, r })
check("which was a Maven import", project and project.maven and project.modules[1].artifactId == "h", project)

local h = client:request_sync("textDocument/hover", at("store("), 20000)
check("hover", h and h.result and h.result.contents.value:find("void store(String s)", 1, true), h)
vim.wait(10000, function() return #vim.diagnostic.get(0) > 0 end)
check("no errors", #vim.diagnostic.get(0, { severity = vim.diagnostic.severity.ERROR }) == 0, vim.diagnostic.get(0))
local b = client:request_sync("cafebabe/build", { module = "h:h" }, 120000)
check("builds", b and b.result and b.result.ok, b)
check("without complaints", #notes == 0, notes)

client:stop()
vim.wait(5000, function() return client:is_stopped() end)
check("stops", client:is_stopped())
vim.fn.delete(work, "rf")
io.stdout:write(failed == 0 and "all passed\n" or failed .. " failed\n")
os.exit(failed == 0 and 0 or 1)
