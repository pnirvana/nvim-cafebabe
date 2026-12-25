# The language server on its own

cafebabe's server is a regular language server for Java, Groovy, Spock, Maven and Gradle. It speaks LSP over stdin and
stdout, so any editor or tool with an LSP client can use it. The Neovim plugin is one such client; this page is for
the others.

## Build and start

It needs a JDK 21 or newer to run; the projects it works on may use older Java versions.

```sh
cd jvm && ./mvnw -q -Dmaven.test.skip=true package   # puts everything into dist/
bin/cafebabe-lsp                                     # or bin\cafebabe-lsp.cmd on Windows
```

`bin/cafebabe-lsp` takes Java from `$CAFEBABE_JAVA_HOME`, else `$JAVA_HOME`, else the `java` on the `PATH`, and
refuses anything older than 21. JVM options go in `$CAFEBABE_JVM_OPTS` (default `-Xmx2g`). The log goes to standard
error, or to a file with `bin/cafebabe-lsp --log <file>`.

Without the script: `java -Xss8m -jar dist/server.jar`. The jar names its libraries and the JDK internals it needs
itself. `dist/` has to stay together: the server also uses `runner.jar`, `maven-ext.jar` and `lombok.jar` from there.

## Project and settings

The workspace is the `rootUri` of `initialize`: the folder with the topmost `pom.xml`, else the folder with
`settings.gradle(.kts)` (or the topmost `build.gradle(.kts)`), else the project folder of a project without either: the
one with an Eclipse `.classpath` or IntelliJ `.iml`, or the folder above the source folder (`src`, `test`) that the
file's package implies. After `initialized` the
server imports the project with the project's own Maven or Gradle (`mvnw` or `gradlew` when there is one); a `pom.xml`
wins over Gradle files in the same folder. Gradle runs with an init script that adds the tasks `cafebabeModel` and
`cafebabeFetch`; the build itself is not changed. Build scripts are not analysed: send no `didOpen` for them, but
`cafebabe/rescan` or `didSave` of any file after they change.
Requests that arrive before the import has finished wait for it, so the first answers can take as long as the
import. When it is done, the server sends `cafebabe/project` (below).

Settings are `initializationOptions`. All are optional:

| Option | Default | |
|---|---|---|
| `jdk` | `$JAVA_HOME` if new enough, else the closest installed JDK | JDK for compiling, running and Maven; Gradle runs on it if its version supports it, else on the newest JDK it supports |
| `mvn` | the project's `mvnw`, else `mvn` | Maven command |
| `gradle` | the project's `gradlew`, else `gradle` | Gradle command |
| `profiles` | `[]` | Maven profiles, `"!name"` turns one off |
| `cache` | `~/.cache/cafebabe` | imported projects, library sources, decompiled classes |
| `autoImport` | `true` | import again when a pom or build script changes on disk |
| `generateSources` | `true` | run the code generators (Maven plugins, or the tasks Gradle's compile tasks depend on) and annotation processors if their code is missing |
| `downloadSources` | `true` | fetch sources of a library on first navigation into it |
| `spring` | `"on"` | Spring diagnostics: missing beans, unknown properties, ... |
| `inspect` | `true` | IntelliJ-style inspections |
| `inspections` | | severities by inspection id: `{ "FieldMayBeFinal": false, "unused": "hint" }` |
| `groovyUnresolved` | `"info"` | severity of names Groovy can only resolve at run time, or `"off"` |
| `format` | | `{ profile, profileName, lineLength, groovy: { indentLabels, alignTables, tabSize } }`; `profile` is an Eclipse formatter XML |

## What it offers through LSP

Completion (with resolve), signature help, hover, definition, declaration, type definition, implementation,
references, document highlights, document symbols (in Java files that use Lombok, with the generated members, `detail` ending in
`· Lombok`), workspace symbols, rename (with prepare, and renaming files),
code actions (quick fixes, extract, inline, organize imports, generate, implement, create test), formatting of
documents and ranges, folding, inlay hints, semantic tokens, call and type hierarchy, and diagnostics published
per file. Positions are UTF-16. Library sources, JDK sources and decompiled classes are files in the cache, so
definitions into them are plain file URIs.

The server also handles `pom.xml` (completion, navigation, hover, diagnostics) and Spring's `application*.yml` and
`.properties` files (completion, navigation, hover, diagnostics). Open them with `didOpen` like the sources.

It uses `$/progress` with `window/workDoneProgress/create` for imports and builds, `window/showMessage` for
problems, and asks for `workspace/semanticTokens/refresh` and `workspace/inlayHint/refresh` after an import.

## Beyond LSP

Everything a Java IDE does beyond editing goes through these messages. The Neovim plugin uses nothing else, so
`lua/cafebabe/` shows how each is used. Paths are absolute file paths, `uri` is a file URI, lines count from 0.

### Notifications from the server

| Method | Params | |
|---|---|---|
| `cafebabe/project` | `{ root, maven, tool, error, mvn, mavenVersion, jdk: { home, version }, profiles, activeProfiles, modules: [{ id, artifactId, version, name, packaging, dir, pom, level, plugins, tree, problems, path, tasks }] }` | after each import; `maven` is true once any build was imported, `tool` is `"maven"`, `"gradle"` or `"plain"` (no build tool; the server then reads `.classpath`, `.iml` or the folders `src`, `test`, `lib` and notices changes on `cafebabe/rescan`). For Gradle `mvn` is the Gradle command, `mavenVersion` Gradle's version, `pom` the build script, `path` the project path (`:app`), `tasks` its task names, and a project without Java has packaging `pom`. `tree` is the dependency tree with `children`, `scope` and `omitted` (the version the build took instead) |
| `cafebabe/test` | `{ run, event, ... }` | a test run reports, see below |
| `cafebabe/status` | `{ text }` | what a running build or download is doing |
| `cafebabe/sources` | `{ artifact, dir, ok, asked }` | sources of a library were downloaded (`ok`) or not; files below `dir` were decompiled and can be swapped for them |

### Requests

| Method | Params | Result |
|---|---|---|
| `cafebabe/build` | `{ module?, file?, test = true, full = false }` | `{ ok, compiled, problems, changed }`: compiles one module (`groupId:artifactId`), the module of a file, or all |
| `cafebabe/test` | `{ module?, file?, classes?, methods?, uids?, package?, all?, debug?, jvmArgs? }` | `{ run, ok, module, port?, command }`: compiles, starts the tests and reports through `cafebabe/test`; `port` is the debug port with `debug` |
| `cafebabe/stop` | `{ run }` | stops a test run |
| `cafebabe/main` | `{ class, module, test?, debug?, args?, jvmArgs? }` | `{ ok, cmd, cwd, env, port? }`: compiles; the client starts `cmd` itself, in a terminal for instance |
| `cafebabe/mains` | `{ uri? }` | `[{ class, file, line, module, test }]`: main methods, of one file or all |
| `cafebabe/tests` | `{ uri }` | `[{ name, class, kind, line, endLine, abstract, children }]`: tests of a file, for gutter signs |
| `cafebabe/testClasses` | `{ uri, type }` | concrete specifications or test classes that run an abstract one's tests |
| `cafebabe/counterpart` | `{ uri }` | `[path]`: the test of a class, or the class of a test |
| `cafebabe/createTest` | `{ uri, type?, framework? }` | `{ path, text, exists }`: a new test class to write |
| `cafebabe/debug` | `{}` | `{ port }`: a Debug Adapter Protocol server on that port (see below) |
| `cafebabe/stepTargets` | `{ uri, line }` | `[{ name, owner, nth, label }]`: calls on a line; pass one as `target` of the DAP `stepIn` to step into that call |
| `cafebabe/completeExpression` | `{ uri, line, text, col }` | completion items for an expression typed while debugging, as at that line |
| `cafebabe/reload` | `{ profiles? }` | imports the Maven or Gradle project again |
| `cafebabe/generateSources` | `{}` | runs the code generators of the pom again |
| `cafebabe/rescan` | `{}` | looks for changes made outside the editor, after running Maven or Gradle for instance |
| `cafebabe/describe` | `{}` | the same as `cafebabe/project` |
| `cafebabe/classes` | `{ query, uri?, all?, picked?, recent? }` | `[{ class, name, package, from, project, internal }]`: classes of the project, nearest to `uri` first; with `all` (the default) or when the project has no match, also of its dependencies and the JDK. Exact names first, then project classes, then libraries; `internal` ones (internal packages, non-public classes) last. Among equal matches, `picked` (class to times chosen) and `recent` (file paths, latest first) come first |
| `cafebabe/class` | `{ class, uri }` | `Location` of a class's source, extracted or decompiled if necessary |
| `cafebabe/locate` | `{ class }` | `{ path, library }`: the file of a class, for stack traces |
| `cafebabe/fqn` | `{ uri, position }` | qualified name of the symbol at the position |
| `cafebabe/jar` | `{ groupId, artifactId, version, classifier?, dir }` | `{ jar, entries }`: one folder of a dependency's jar |
| `cafebabe/jarFile` | `{ groupId, artifactId, version, classifier?, file }` | `{ path }` of a text file from the jar, or null |
| `cafebabe/downloadSources` | `{ uri }` | fetches sources for the decompiled file; answers with `cafebabe/sources` |
| `cafebabe/attached` | `{ textDocument, position }` | `Location` in the real sources that matches one in a decompiled file |
| `cafebabe/beans` | `{}` | `[{ name, type, primary, conditional, module, location }]`: Spring beans |
| `cafebabe/endpoints` | `{}` | `[{ method, path, handler, location }]`: Spring HTTP endpoints |
| `cafebabe/hierarchyItem` | `{ item }` | the call or type hierarchy item as it is after edits, or null |

`callHierarchy/outgoingCalls` also takes `implementations: true`; then an abstract method's result includes the
methods that implement it, marked `implementation: true`. Hierarchy items carry `data` with `in` (the class),
`pkg`, `test` and `library` for display.

### Test events

`cafebabe/test` notifications share the `run` of the request. `event` is one of:

| Event | Fields |
|---|---|
| `plan` | `count` of tests |
| `test` | `id`, `parent`, `name`, `container`, `class`, `method`, `home` (the class that declares an inherited test) |
| `start` | `id` |
| `finish` | `id`, `status` (`passed`, `failed`, `skipped`), `ms`; for failures `type`, `message`, `trace`, `expected`, `actual` |
| `out` | `text`, `id` of the test that printed it or none, `err` |
| `error` | `message`, `trace`: the run could not start |
| `done` | `code`: the run has ended |

## Debugging

`cafebabe/debug` starts a Debug Adapter Protocol server and answers with its port; connect a DAP client to
`127.0.0.1` on that port. It supports `attach` (and `launch`, which attaches too) with `hostName`, `port` and
`timeout`: start the program or tests with `debug: true` first, and attach to the `port` they answer with.
Breakpoints may have conditions, hit counts and log messages; there are exception breakpoints, evaluation,
setting variables and restarting frames. Two additions to DAP: `stepIn` takes a `target` from
`cafebabe/stepTargets`, and `redefineClasses` with `{ classes }`, the `changed` list of a `cafebabe/build`, hot swaps
them into the running program.
