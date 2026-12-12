package cafebabe

import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class SyntaxSpec extends Specification {
    @TempDir Path root

    /** Applies what is offered for the first error. */
    private String fixed(String name, String text) {
        def f = root.resolve("src/main/java/$name")
        Files.createDirectories(f.parent)
        Files.writeString(f, text)
        def engine = new Engine(root.resolve('cache'))
        engine.project(Project.plain(root), Path.of(System.getProperty('java.home')))
        def s = engine.sources.get(f), d = engine.diagnostics(s)[0].asJsonObject
        def at = s.text.offset(d.getAsJsonObject('range').getAsJsonObject('start'))
        def e = new Syntax(s).fix(J.str(d, 'code'), J.str(d, 'message'), at)?.edits()?.first()
        e ? text.substring(0, e.start()) + e.text() + text.substring(e.end()) : null
    }

    def "repairs Java: #before"() {
        expect:
        fixed('A.java', "class A {\n    void m() {\n        $before\n    }\n}\n") == (after == null ? null : "class A {\n    void m() {\n        $after\n    }\n}\n")

        where:
        before                               || after
        'int i = 1'                          || 'int i = 1;'
        'int i = 1 // one'                   || 'int i = 1; // one'
        'int i = 1\n        int j = 2;'      || 'int i = 1;\n        int j = 2;'
        'm(;'                                || null
        'Math.abs(1;'                        || 'Math.abs(1);'
        'int[] x = {1, 2;'                   || 'int[] x = {1, 2};'
        'if (true { }'                       || 'if (true) { }'
        'String s = "abc;'                   || 'String s = "abc";'
        'System.out.println("abc);'          || 'System.out.println("abc");'
        "char c = 'a;"                       || "char c = 'a';"
        'if (true) {\n            m();'      || 'if (true) {\n            m();\n        }'
        'int class = 1;'                     || null
    }

    def "repairs Groovy: #before"() {
        expect:
        fixed('A.groovy', "class A {\n    void m() {\n        $before\n    }\n}\n") == "class A {\n    void m() {\n        $after\n    }\n}\n"

        where:
        before                               || after
        'println(1'                          || 'println(1)'
        'def x = [1, 2'                      || 'def x = [1, 2]'
        'if (true {\n        }'              || 'if (true) {\n        }'
        "def s = 'abc"                       || "def s = 'abc'"
        'if (true) {\n            m()'       || 'if (true) {\n            m()\n        }'
    }
}
