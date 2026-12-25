# cafebabe

Java, Groovy, Spock, Maven, Gradle, Spring and Lombok support for Neovim, built around its own language server. One symbol model covers
all languages, so navigation, references and renames cross between Java, Groovy and specs. No jdtls, no
groovy-language-server, no neotest. The debugger has its own window; `nvim-dap` connects it.

## Install (LazyVim)

Needs Neovim 0.11 and JDK 21 or newer for the server (projects can use any JDK from 8). `mvn` and `gradle` are only needed for
projects without a Maven or Gradle wrapper.

```lua
-- ~/.config/nvim/lua/plugins/cafebabe.lua
return {
  {
    "pnirvana/nvim-cafebabe",
    ft = { "java", "groovy", "xml", "yaml", "jproperties" },
    cmd = "Cafebabe",
    opts = {},
  },
  -- These attach to the same files and would show everything twice.
  { "nvim-java/nvim-java", enabled = false },
}
```

lazy.nvim compiles the server with Maven on install, which downloads its dependencies the first time. Run
`:Lazy build nvim-cafebabe` to repeat that step, and `:checkhealth cafebabe` if something is off.

**Early version.** So far it has only been tested on macOS (Apple silicon) with Neovim 0.11.6 and LazyVim. Linux and
Windows are untested. Maven 3.6.3, 3.8, 3.9, 3.10 and 4.0.0-rc-7 work, installed or through `mvnw`; Gradle 6.9, 8.10 and
9.1 through `gradlew`, with Groovy or Kotlin build scripts.

A project's `mvnw` or `gradlew` is preferred over `mvn` or `gradle`, also when it lies in a parent folder of the same Git
repository or is not marked executable. Opening a project runs its Maven or Gradle build setup, so only open projects you
trust.

## What it does

- **Code**: completion with auto-import, diagnostics while typing, go to definition (into library sources, the JDK
  and decompiled classes), implementations, references, hover, signature help, rename (including Groovy properties
  and their Java accessors), file renames and moves, call and type hierarchy, semantic highlighting, inlay hints,
  formatting (Eclipse profiles for Java; aligned data tables for Spock).
- **Class search** (`<leader>jf`): project classes by the starts of words in the name, as in IntelliJ: `ordha` and
  `OrdHa` find `OrderCommandHandlers`, `controller` finds `OrderController`; or by package (`util.Map.Entry`). `<a-l>` in
  the picker adds dependencies and the JDK, and they are searched anyway when nothing in the project matches. Exact names
  come first, then your classes, then libraries; internal and non-public library classes come last. Among equal matches,
  classes you picked before and recently opened ones come first, then the current module. Library classes open as
  source or decompiled.
- **Spock**: typed data variables, block labels, mocks and interactions, feature names everywhere.
- **Lombok**: understood everywhere, Groovy included. Getters, setters, `with` methods, builders and `@Singular`
  adders lead to their field and are renamed with it. `lombok.config` is respected. The members Lombok generates appear in the
  outline (`<leader>cs`, `<leader>ss`, outline.nvim) marked `· Lombok`, and jump to the field or annotation behind them.
  A logger annotation whose library is missing is reported, with the ones that would work as fixes.
- **Spring**: completion, documentation, navigation and checks in `application*.yml`/`.properties`, for library
  properties and your own `@ConfigurationProperties`; `${...}` placeholders in code; warnings for missing or ambiguous
  beans and wrong path variables; `gI` on an injection point goes to the bean; `gd` on a URL in a test goes to the
  controller. Renaming a property field updates configuration files and `@Value`.
  Spring Data query methods are completed, checked against the entity and renamed with its properties. SpEL finds beans
  and parameters, `gI` on advice goes to the methods it applies to, and routes in WebFlux and MVC router functions are
  listed with the other endpoints. Beans from XML and from library configurations count as well.
- **Inspections**: about 50 of IntelliJ's, most with a quick fix, for Java, Groovy, Spock and Spring: `==` on strings,
  possible null dereferences, unused code, loops and lambdas that can be simpler, conditions Spock ignores,
  `@Transactional` on a private method, circular dependencies, pointcuts that match nothing. `:h cafebabe-inspections`
  lists them.
- **Actions** (`<leader>ca`): insert a missing `;`, bracket, brace or quote, import, organize imports, create class/method/field, implement methods, try/catch and
  throws, generate constructor/accessors/equals/toString, extract variable/constant/method, inline variable,
  create test.
- **Build**: incremental, mixed Java and Groovy, with the project's own Groovy version, into Maven's `target` or Gradle's `build`
  folders, so Gradle and Maven find the classes up to date.
  Errors go to the quickfix list.
- **Tests**: JUnit 3 to 6, Spock and TestNG, started without Maven or Gradle, with the settings of Surefire or of the
  `test` task (JVM arguments, system properties, environment). Live tree, output per test, rerun of exactly what
  failed, failures as diagnostics, watch mode. Specifications and test classes that inherit tests; an abstract one
  asks which of its classes should run.
- **Debug**: main classes and tests in one [window](#debugging) with frames, variables, watches and console; values at
  the end of the code lines; conditions, hit counts and log points; evaluation in Java and Groovy frames;
  stepping that skips Groovy and Spock internals; hot swap.
- **Generated sources**: after importing, the pom's code generators (OpenAPI, Avro, JAXB, ANTLR, ...) and annotation
  processors (MapStruct, ...) run if their code is missing, and Maven is asked which folders they use, wherever those
  are. `<leader>jG` runs them again, for example after changing a schema. `maven = { generate_sources = false }` leaves
  that to you. In Gradle builds the tasks that the compile tasks depend on run, for example `openApiGenerate`. Classes
  a build has compiled without Cafebabe finding their source are used as they are and open
  decompiled.
- **Maven**: automatic import, lifecycle/plugins/dependencies/profiles window, where dependencies unfold down to the
  packages, classes and files in their jar, search over all dependencies including transitive ones, goals, completion and navigation in
  `pom.xml`, adding dependencies from Maven Central.
- **Gradle**: builds with a `settings.gradle(.kts)` or `build.gradle(.kts)` and no `pom.xml` are imported through
  Gradle itself, with an init script that reads each project's source sets, resolved classpaths, compiler settings
  and `test` task. Saving a build script imports again. The same window lists each project's tasks and its
  dependency tree; `:Cafebabe gradle <tasks>` runs tasks, and dependencies from Maven Central go into `build.gradle`.
- **Without a build tool**: the project folder is the one with Eclipse's `.classpath` (also written by VS Code) or
  IntelliJ's `.iml`, whose source folders, libraries and language level are used; otherwise it follows from the
  file's package, e.g. `hello` for `hello/src/com/acme/Main.java`. Then `src` (or `src/main/java`) holds the code,
  `test` or `tests` the tests, and every jar in `lib` or `libs` is a library. Classes go to `out/production` and
  `out/test` (Eclipse: its output folder). New jars are noticed when Neovim gets the focus back.

## Other editors

The language server works on its own, over stdin and stdout: `bin/cafebabe-lsp` starts it for any LSP client.
[`doc/server.md`](doc/server.md) describes the settings and the requests beyond LSP for tests, runs, Maven and
debugging.

## Keys

Buffer-local in Java and Groovy files; everything is also under `:Cafebabe <Tab>`. LazyVim's LSP, code action,
format and debug keys work as usual.

| Key | | Key | |
|---|---|---|---|
| `<leader>tr` | run nearest test | `<leader>jb` / `jB` | build module / rebuild all |
| `<leader>tt` | run file | `<leader>jr` / `jd` | run / debug main class |
| `<leader>tT` / `tp` | run module / package | `<leader>jl` / `js` | run last / stop |
| `<leader>tl` / `tf` | run last / failed | `<leader>jh` | hot swap while debugging |
| `<leader>td` | debug nearest | `<leader>jt` / `jT` | go to / create test |
| `<leader>ts` / `to` | test window / output | `<leader>jo` / `jg` / `ji` | organize imports / generate / implement |
| `<leader>tS` / `tw` | stop / watch | `<leader>jm` / `jR` | Maven/Gradle window / reload project |
| `<leader>je` | Spring endpoints | `<leader>jn` | Spring beans |
| `<leader>jc` / `jC` | call hierarchy / class hierarchy | `gai` / `gao` | callers / calls in a picker (LazyVim) |
| `<leader>jD` | find dependency, also transitive | `<leader>jG` | generate sources |
| `<leader>jf` | find class (`<a-l>`: also in dependencies) | visual `<leader>jv` `jc` `jm` | extract variable, constant, method |

In the Maven/Gradle window `/` searches all dependencies, folded or not, and unfolds the tree to the one you pick; `n` and
`N` then go to the other places that need it. Grey entries are the ones Maven takes from another place in the tree,
with `→` and the version used if it differs. `?` searches just the visible lines.

The hierarchy window is a tree that loads as you unfold it (`l`, `h`, `<Tab>`). `s` switches between callers and calls,
or subtypes and supertypes; `<CR>` goes to the code, `p` shows it and stays, `b` starts over from an entry and `<BS>`
goes back, `t` leaves out tests.

`g?` lists the keys of the test, Maven, hierarchy and debugger windows.

## Debugging

Set breakpoints with `<leader>db` and start with `<leader>jd` (main class) or `<leader>td` (nearest test). When the program
pauses, the panel below the code shows frames on the left and variables on the right; while it runs, its console.
`:Cafebabe debugger` or `<leader>du` opens and closes it.

In the code, while paused:

| Key | | Key | |
|---|---|---|---|
| `n` / `F8` | step over | `c` / `F9` | continue |
| `i` / `F7` | step into, JDK and Lombok code included; asks which call if there are several | `r` | run to cursor |
| `o` / `Shift-F8` | step out | `K` | evaluate under the cursor, or the selection |
| `b` | toggle breakpoint | `B` | edit breakpoint: condition, hit count, log message |
| `q` | stop; leaves an attached program running | `I` | your normal keys until the next stop |

Your own mappings return as soon as the program continues. `debug = { keys = false }` keeps only the F keys.

In the panel, `1` `2` `3` switch between Debugger, Console and Breakpoints. Moving through the frames shows the code and
variables of each; library frames are folded. In the variables, Enter unfolds, `e` changes a value or the
expression of a watch, `w` and `a` add watches, `x` removes one. Expressions are completed while you type them; Tab goes
through the list. `t` shows another thread, `R` runs a frame again. The list of breakpoints switches them on and
off with Space, edits with `e` and deletes with `dd`; it also has the caught and uncaught exceptions.

Stopped in a Spock feature, the title shows the row of the data table. A main class keeps its terminal as console, so
input and colours work; log points appear next to it. A test's output is in the console and the test window.

Other front ends such as nvim-dap-ui, nvim-dap-view and nvim-dap-virtual-text are kept out of Java and Groovy sessions and
work as before for everything else. `debug = { ui = false }` hands the sessions back to them.

## Status

lualine shows the server's state in Java, Groovy, `pom.xml` and Spring configuration files: `✓ cafebabe` when ready, a
spinner while it starts, imports, builds or takes longer than half a second to answer, and `✗`/`○` with the reason when
it stopped or is not attached. `:Cafebabe status` explains it. Set `statusline = false` to leave lualine alone; for other
statuslines use `require("cafebabe").status()`.

## Configuration

Defaults are in [`lua/cafebabe/config.lua`](lua/cafebabe/config.lua). Most useful:

```lua
opts = {
  jdk = "/path/to/jdk",          -- otherwise JAVA_HOME or the installed JDK closest to the project's level
  format = { profile = vim.fn.stdpath("config") .. "/code-styles/eclipse-java-formatter.xml", profile_name = "Default" },
  build = { on_save = true },    -- compile on save, and hot swap during a debug session
  test = { open = "always" },    -- "failure" (default) or "never"
  diagnostics = {
    groovy_unresolved = "warn",  -- names Groovy may only resolve at run time
    inspections = { FieldMayBeFinal = false, unused = "hint" }, -- severity by id; inspections = false: none
  },
}
```

A library opens decompiled at first while its sources are downloaded from your Maven repositories; the source then takes
the place of the decompiled file. With `maven.download_sources = false` that only happens when you ask for it, with
`<leader>ca` in the decompiled file or `:Cafebabe download-sources`. `:Cafebabe mvn dependency:sources` fetches them for
all dependencies. References searched from a library file are those in the project you opened it from.

`:Cafebabe add-dependency` sends your search text to Maven Central.

Groovy formatting has its own options, shown with their defaults:

```lua
format = {
  groovy = {
    indent_labels = false, -- true indents code below given:, when:, then:, ... (also while typing)
    align_tables = true,   -- line up the columns of data tables
    indent_size = nil,     -- default: the buffer's shiftwidth
  },
}
```

## Limits

- IntelliJ has well over a thousand inspections and follows values through the whole program. Null and constant checks
  here look at one method at a time.
- Spring: conditions on library beans are not evaluated, so a missing bean is only reported when no library could supply
  it. Beans registered in code, JPQL and SQL in `@Query`, and Spring Security, Cloud and Integration specifics are not
  analysed. `this`, `target` and `args` in pointcuts are taken to match. `diagnostics.spring = false` turns all Spring
  checks off.
- Renames don't reach JSON field names or untyped maps, which may matter for classes used as request bodies.
- Kotlin is not supported: Kotlin sources are not analysed, though classes that Gradle compiled from them are on the
  classpath. Gradle builds import only the `main` and `test` source sets of each project (not, for example,
  `integrationTest` or `testFixtures`), and projects of included builds count as libraries.
- Groovy is dynamic: names that can't be resolved statically are reported as information, not as errors.
- The built-in compiler runs no Maven plugins. Run `mvn generate-sources` once for generated code; output in
  `target/generated-sources` is picked up.
- Hot swap can only replace method bodies, and the debugger cannot change `final` fields; both are limits of the JVM.

## Development

```
cd jvm && mvn package                                    # build the server into dist/, run its Spock specs
nvim --clean --headless -l tests/e2e.lua <path to nvim-dap>   # end-to-end test on testdata/sample
nvim --clean --headless -l tests/debug.lua <path to nvim-dap> # the debugger window
nvim --clean --headless -l tests/spring.lua             # the same for Spring and Lombok
nvim --clean --headless -l tests/inheritance.lua <path to nvim-dap>  # specifications that extend others
nvim --clean --headless -l tests/generated.lua          # code from Maven plugins and annotation processors
nvim --clean --headless -l tests/hierarchy.lua          # the call and type hierarchy window
nvim --clean --headless -l tests/standalone.lua         # the server alone, through bin/cafebabe-lsp
nvim --clean --headless -l tests/maven.lua mvnw 3.9.12   # one Maven version; options are listed in the file
nvim --clean --headless -l tests/gradle.lua             # a Gradle build: import, generators, tests, tasks
nvim --clean --headless -l tests/plain.lua              # projects without Maven or Gradle
nvim --clean --headless -l tests/library.lua            # dependencies: sources, decompiled code, references
nvim --clean --headless -l tests/indent.lua             # typing Spock code with indented labels
```

`jvm/server` is the language server, test/run service and debug adapter; `jvm/runner` runs inside the project's JVM
(compiler and test launcher, Java 8 bytecode); `jvm/maven-ext` exports the project model from a real Maven run, as
`jvm/server/src/main/resources/cafebabe/gradle/cafebabe.init.gradle` does from a Gradle run.

## License

[MIT](LICENSE)
