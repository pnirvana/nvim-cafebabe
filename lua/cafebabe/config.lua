local M = {}

---@class cafebabe.Config
M.defaults = {
  --- JDK used for the project (compiling, running, Maven). Default: $JAVA_HOME when new enough, otherwise the
  --- closest installed JDK to the project's language level.
  jdk = nil, ---@type string?
  server = {
    java_home = nil, ---@type string? JDK 21+ that runs the language server itself
    jvm_args = { "-Xmx2g" },
  },
  maven = {
    command = nil, ---@type string? default: the project's mvnw (also from a parent folder in the repository), else mvn
    profiles = {}, ---@type string[]
    auto_import = true, -- re-import when a pom.xml changes
    generate_sources = true, -- run code generators (OpenAPI, Avro, JAXB, ...) and annotation processors if their code is missing
    download_sources = true, -- fetch library sources on first navigation
  },
  --- Gradle builds are imported when there is no pom.xml; auto_import, generate_sources and download_sources
  --- above apply to them as well.
  gradle = {
    command = nil, ---@type string? default: the project's gradlew (also from a parent folder in the repository), else gradle
  },
  format = {
    --- Eclipse formatter profile for Java, e.g. vim.fn.stdpath("config") .. "/code-styles/eclipse.xml"
    profile = nil, ---@type string?
    profile_name = nil, ---@type string?
    line_length = 120,
    groovy = {
      indent_labels = false, -- indent code below Spock labels (given:, when:, then:, ...)
      align_tables = true, -- line up the columns of data tables
      indent_size = nil, ---@type integer? default: the buffer's shiftwidth
    },
  },
  diagnostics = {
    --- Names Groovy can only resolve at run time: "error" | "warn" | "info" | "hint" | "off"
    groovy_unresolved = "info",
    --- Missing or ambiguous beans, unknown configuration properties, wrong path variables
    spring = true,
    --- IntelliJ-style inspections by id, e.g. { FieldMayBeFinal = false, unused = "hint" }; false turns all off.
    --- Severities: "error" | "warn" | "info" | "hint". The ids are in :h cafebabe-inspections
    inspections = {}, ---@type table<string, string|false>|false
  },
  build = {
    on_save = false, -- compile the module (and hot swap while debugging) whenever a file is written
  },
  test = {
    open = "failure", ---@type "always"|"failure"|"never" when to show the test window
    signs = true,
    jvm_args = {}, ---@type string[]
    height = 15,
  },
  run = { height = 15 },
  hierarchy = { width = 60 }, -- the call and type hierarchy window
  debug = {
    ui = true, -- the debugger window; false leaves Java and Groovy sessions to nvim-dap-ui or another front end
    keys = true, -- n, i, o, c, ... in the code while paused; F7, F8, Shift-F8 and F9 always work
    inline_values = true, -- values of variables at the end of the line
    height = 15,
  },
  templates = true, -- fill new, empty .java and .groovy files
  statusline = true, -- show the server state in lualine; elsewhere use require("cafebabe").status()
  keymaps = true, -- buffer-local; see :h cafebabe-keymaps
  icons = {
    run = "▷", running = "◌", passed = "✓", failed = "✗", skipped = "○",
    open = "▾", closed = "▸",
  },
}

M.options = vim.deepcopy(M.defaults)

function M.setup(opts)
  M.options = vim.tbl_deep_extend("force", vim.deepcopy(M.defaults), opts or {})
end

return setmetatable(M, { __index = function(_, k) return M.options[k] end })
