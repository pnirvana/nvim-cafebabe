local M = {}

function M.check()
  local h, server = vim.health, require("cafebabe.server")
  h.start("cafebabe")
  if vim.fn.has("nvim-0.11") == 1 then h.ok("Neovim " .. tostring(vim.version())) else h.error("Neovim 0.11 or newer is required") end
  local home = server.java_home()
  if home then h.ok("Server runs on JDK " .. tostring(server.jdk_version(home)) .. " (" .. home .. ")") else h.error("No JDK 21 or newer found", "Install one or set server.java_home") end
  h.info("JDKs: " .. table.concat(vim.tbl_map(function(j) return tostring(j.version) end, server.jdks()), ", "))
  if server.built() then h.ok("Server is built") else h.error("Server is not built", "Run :Lazy build nvim-cafebabe") end
  if vim.fn.executable("mvn") == 1 then h.ok("mvn found") else h.info("mvn is not on the PATH; only projects with ./mvnw will work") end
  if vim.fn.executable("gradle") == 1 then h.ok("gradle found") else h.info("gradle is not on the PATH; only Gradle builds with ./gradlew will work") end
  if pcall(require, "dap") then h.ok("nvim-dap found") else h.warn("nvim-dap is missing", "Install it to debug") end
  for _, l in ipairs({ "java", "groovy" }) do
    if pcall(vim.treesitter.language.inspect, l) then h.ok("Treesitter parser for " .. l) else h.warn("No treesitter parser for " .. l, ":TSInstall " .. l) end
  end
  for _, c in ipairs(vim.lsp.get_clients()) do
    if c.name == "jdtls" or c.name == "groovyls" then h.warn(c.name .. " is also running", "Disable it; cafebabe replaces it") end
  end
  for root, p in pairs(server.projects) do
    h.info(("%s: %d modules, JDK %s"):format(root, #p.modules, p.jdk and p.jdk.version or "none"))
    if p.maven and type(p.mvn) == "table" then h.info((p.tool == "gradle" and "Gradle " or "Maven ") .. tostring(p.mavenVersion) .. ": " .. table.concat(p.mvn, " ")) end
    if p.error and p.error ~= vim.NIL then h.error("Import failed: " .. p.error) end
  end
end

return M
