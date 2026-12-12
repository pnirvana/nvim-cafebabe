-- Run by lazy.nvim after install and update.
local ok, err = require("cafebabe.server").build()
if not ok then error(err) end
