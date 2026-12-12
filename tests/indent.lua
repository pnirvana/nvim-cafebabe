-- Typing Groovy with indented Spock labels: nvim --clean --headless -l tests/indent.lua
local root = vim.fs.dirname(vim.fs.dirname(vim.fs.abspath(debug.getinfo(1, "S").source:sub(2))))
vim.opt.rtp:prepend(root)
vim.cmd("enew")
vim.bo.shiftwidth, vim.bo.expandtab, vim.bo.autoindent = 4, true, true
require("cafebabe.indent").attach(0)
local typed = {
  "class A extends Specification {", 'def "max"() {', "given:", "def l = [1].collect { x ->", "x + 1", "}", "def m = [a: 1]", "",
  'when: "called"', "foo(", "1, b: 2", ")", "then:", "l == 2", "}", "", "def helper() {", "1", "}", "}",
}
vim.api.nvim_feedkeys(vim.keycode("i" .. table.concat(typed, "<CR>") .. "<Esc>"), "tx", false)
local want = [[
class A extends Specification {
    def "max"() {
        given:
            def l = [1].collect { x ->
                x + 1
            }
            def m = [a: 1]

        when: "called"
            foo(
                1, b: 2
            )
        then:
            l == 2
    }

    def helper() {
        1
    }
}]]
local function compare(name)
  local got = table.concat(vim.api.nvim_buf_get_lines(0, 0, -1, false), "\n")
  io.stdout:write(got == want and "ok    " .. name .. "\n" or "FAIL  " .. name .. "\n" .. got .. "\n")
  return got == want
end
local ok = compare("typing")
vim.cmd("normal! gg=G")
ok = compare("reindenting keeps it") and ok
os.exit(ok and 0 or 1)
