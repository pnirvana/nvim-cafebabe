package cafebabe

import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class InspectionSpec extends Specification {
    static final String NULLABLE = '@interface Nullable { }\n'

    @TempDir Path root
    Engine engine

    private source(String file, String text) {
        def f = root.resolve(file)
        Files.createDirectories(f.parent)
        Files.writeString(f, text)
        def spec = root.resolve('src/main/groovy/spock/lang/Specification.groovy')
        Files.createDirectories(spec.parent)
        Files.writeString(spec, 'package spock.lang\nclass Specification { }')
        engine = new Engine(root.resolve('cache'))
        engine.project(Project.plain(root), Path.of(System.getProperty('java.home')))
        engine.sources.get(f)
    }

    private List<Finding> java(String text) {
        def s = source('src/main/java/A.java', text)
        assert errors(s) == []
        engine.inspections.of(s)
    }

    private List<String> errors(s) { engine.unit(s).diagnostics().findAll { it.get('severity').asInt == 1 }.collect { it.get('message').asString } }

    private static String apply(String s, Finding.Fix f) {
        f.edits().sort(false) { -it.start() }.inject(s) { r, e -> r.substring(0, e.start()) + e.text() + r.substring(e.end()) }
    }

    private static String body(String code) { "import java.util.*; import java.util.function.*; import java.util.stream.*;\nclass A { Object f(String a, String b, Object o, List<String> l, Optional<String> opt, int i, int[] ns) throws Exception {\n$code\n} static String up(String x) { return x; } }" }

    def "finds #id in: #code"() {
        given:
        def text = body(code)

        when:
        def all = java(text)

        then:
        all*.id() == [id]

        when:
        def fixed = apply(text, all[0].fixes()[0])
        def again = source('src/main/java/A.java', all[0].fixes()[0].imports() ? "import ${all[0].fixes()[0].imports()[0]}; $fixed".toString() : fixed)

        then: "the fix is right, compiles and settles it"
        fixed.contains(result)
        errors(again) == []
        engine.inspections.of(again)*.id().every { it != id }

        where:
        code                                                                                    | id                                       || result
        'return a == b;'                                                                        | 'StringEquality'                         || 'return Objects.equals(a, b);'
        'return a != "x";'                                                                      | 'StringEquality'                         || 'return !"x".equals(a);'
        'return Integer.valueOf(i) == Integer.valueOf(3);'                                      | 'NumberEquality'                         || 'Objects.equals(Integer.valueOf(i), Integer.valueOf(3))'
        'return l.isEmpty() == false;'                                                          | 'PointlessBooleanExpression'             || 'return !l.isEmpty();'
        'return l.size() > 0;'                                                                  | 'SizeReplaceableByIsEmpty'               || 'return !l.isEmpty();'
        'return a.length() == 0;'                                                               | 'SizeReplaceableByIsEmpty'               || 'return a.isEmpty();'
        'double d = i / 3; return d;'                                                           | 'IntegerDivisionInFloatingPointContext'  || 'double d = (double) i / 3;'
        'if (i > 3) { return true; }\nreturn false;'                                            | 'SimplifiableIfStatement'                || 'return i > 3;'
        'if (a == null) return false; else return true;'                                        | 'SimplifiableIfStatement'                || 'return a != null;'
        'if (o instanceof String && i > 0) {\n    String s = (String) o;\n    return s;\n}\nreturn 1;' | 'PatternVariableCanBeUsed'        || 'if (o instanceof String s && i > 0) {\n    return s;'
        'try { l.clear(); } catch (RuntimeException e) { }\nreturn 1;'                          | 'CatchMayIgnoreException'                || 'catch (RuntimeException ignored)'
        'return opt.get();'                                                                     | 'OptionalGetWithoutIsPresent'            || 'return opt.orElseThrow();'
        'return l.stream().findFirst().get();'                                                  | 'OptionalGetWithoutIsPresent'            || 'findFirst().orElseThrow()'
        'return l.stream().filter(x -> x.length() > 2).findAny().isPresent();'                  | 'SimplifyStreamApiCallChains'            || 'l.stream().anyMatch(x -> x.length() > 2)'
        'l.stream().forEach(System.out::println); return 1;'                                    | 'SimplifyStreamApiCallChains'            || 'l.forEach(System.out::println)'
        'List<String> x = new ArrayList<String>(); return x;'                                   | 'Convert2Diamond'                        || 'new ArrayList<>()'
        'Runnable r = new Runnable() { @Override public void run() { l.clear(); } }; return r;'           | 'Convert2Lambda'                         || 'Runnable r = () -> l.clear();'
        'Function<String, String> g = x -> x.trim(); return g;'                                 | 'Convert2MethodRef'                      || 'g = String::trim;'
        'Function<String, String> g = x -> up(x); return g;'                                    | 'Convert2MethodRef'                      || 'g = A::up;'
        'Function<String, Object> g = x -> new StringBuilder(x); return g;'                     | 'Convert2MethodRef'                      || 'StringBuilder::new'
        'int sum = 0; for (int k = 0; k < ns.length; k++) { sum += ns[k]; } return sum;'        | 'ForLoopReplaceableByForEach'            || 'for (int item : ns) { sum += item; }'
        'for (int k = 0; k < l.size(); k++) {\n    String x = l.get(k);\n    x.length();\n    System.out.println(x);\n}\nreturn 1;'.replace('    x.length();\n', '') | 'ForLoopReplaceableByForEach' || 'for (String x : l) {\n    System.out.println(x);'
        'int unneeded = 3;\nreturn 1;'                                                          | 'unused'                                 || '{\nreturn 1;'
    }

    def "finds #id without a fix in: #code"() {
        expect:
        java(body(code))*.id() == [id] - null

        where:
        code                                                              | id
        'a.trim(); return 1;'                                             | 'ResultOfMethodCallIgnored'
        'l.stream().map(String::trim); return 1;'                         | 'ResultOfMethodCallIgnored'
        'if (a == null) { return a.length(); } return 1;'                 | 'DataFlowIssue'
        'return a != null || a.length() > 1;'                             | 'DataFlowIssue'
        'if (a != null && b != null) return 1; else return 2;'            | null
        'return a.equals(i);'                                             | 'EqualsBetweenInconvertibleTypes'
        'return l.contains(i);'                                           | 'SuspiciousMethodCalls'
        'return a.equals(a);'                                             | 'EqualsWithItself'
        'a = a; return 1;'                                                | 'SillyAssignment'
        'return i == i;'                                                  | 'ConstantValue'
        'String r = ""; for (String x : l) r += x; return r;'             | 'StringConcatenationInLoop'
        'int n = compute(); return 1; } int compute() { return 1;'        | 'unused'
    }

    def "stays quiet about: #code"() {
        expect:
        java(body(code))*.id() == []

        where:
        code << [
                'return a == null || a.length() > 1;',
                'if (a == null) { a = ""; return a.length(); } return a.length();',
                'if (opt.isPresent()) { return opt.get(); } return 1;',
                'return a.equals(o);',
                'return l.remove(i);',
                'try { l.clear(); } catch (RuntimeException e) { /* fine */ } return 1;',
                'try { l.clear(); } catch (RuntimeException ignored) { } return 1;',
                'double d = 10 / 5; return d;',
                'Function<Integer, String> g = x -> x.toString(); return g;',
                'for (int k = 0; k < l.size(); k++) { System.out.println(k + l.get(k)); } return 1;',
                'for (int k = 0; k < ns.length; k++) { ns[k] = 1; } return 1;',
                'Runnable r = new Runnable() { @Override public void run() { System.out.println(this); } }; return r;',
                'StringBuilder r = new StringBuilder(); for (String x : l) { String y = ""; y += x; r.append(y); } return r;',
                'l.remove("x"); l.add("y"); a.intern(); return 1;',
                'int n = 0; l.forEach(x -> x.trim().length()); return n;',
                '//noinspection StringEquality\nreturn a == b;',
                '@SuppressWarnings("unused") int n = 3; return 1;',
        ]
    }

    def "looks at members"() {
        expect:
        java(text)*.message() == expected

        where:
        text                                                                                          || expected
        'class A { private int n; void f() { n = 2; } }'                                              || ["Private field 'n' is assigned but never read"]
        'class A { private int n = 1; int f() { return n; } }'                                        || ["Field 'n' may be final"]
        'class A { private int n; A(int n) { this.n = n; } int f() { return n; } }'                   || ["Field 'n' may be final"]
        'class A { private int n; A(int n) { this.n = n; } A() { } int f() { return n; } }'           || []
        'class A { private int n; int f() { return n++; } }'                                          || []
        'class A { private void g() { } }'                                                            || ["Private method 'g' is never used"]
        'class A { private void readObject(java.io.ObjectInputStream s) { } }'                        || []
        'class A { public boolean equals(Object o) { return true; } }'                                || ["'A' defines equals() but not hashCode()", 'Overrides Object.equals() without @Override']
        '@SuppressWarnings("unused") class A { private void g() { } }'                                || []
        'class A { @Nullable String g() { return null; } int f() { return g().length(); } }\n' + NULLABLE                         || ["'g()' may return null"]
        'class A { @Nullable String g() { return null; } int f() { String x = g(); return x.length(); } }\n' + NULLABLE           || ["'x' may be null: 'g()' is nullable"]
        'class A { @Nullable String g() { return null; } int f() { String x = g(); if (x == null) return 1; return x.length(); } }\n' + NULLABLE || []
    }

    def "severities can be changed and inspections switched off"() {
        given:
        def s = source('src/main/java/A.java', body('return a == b;'))
        engine.settings = J.obj('inspections', J.obj('StringEquality', level))

        expect:
        engine.inspections.of(s)*.severity() == expected

        where:
        level   || expected
        'error' || [1]
        'hint'  || [4]
        false   || []
    }

    def "Groovy and Spock: #code"() {
        given:
        def text = "import spock.lang.Specification\nclass ASpec extends Specification {\n    def 'f #shown'() {\n$code\n    }\n}\n".toString()

        when:
        def s = source('src/test/groovy/ASpec.groovy', text)
        def all = engine.inspections.of(s)

        then:
        all*.id() == ids
        !fixed || apply(text, all[0].fixes()[0]).contains(fixed)

        where:
        code                                                            | ids                            || fixed
        'given:\ndef x = 1\nexpect:\nx == 1'                            | []                             || null
        'given:\ndef x = 1\nexpect:\ntrue'                              | ['unused']                     || null
        'when:\ndef x = 1\nthen:\nx = 2'                                | ['SpockAssignmentInCondition'] || 'x == 2'
        'when:\ndef x = 1\nx == 1\nthen:\nx == 1'                       | ['SpockConditionIgnored']      || 'assert x == 1'
        'when:\ndef x = 1\nexpect:\nx == 1'                             | ['SpockWhenWithoutThen']       || null
        'expect:\na == 1\nwhere:\na | b\n1 | 2'                         | ['unused']                     || null
        'expect:\na == 1\nwhere:\na | shown\n1 | 2'                     | []                             || null
        'expect:\na == c\nwhere:\na | b\n1 | 1\nc = b'                  | []                             || null
        'given:\ndef x = "a"\nexpect:\nx.equals("b")'                   | ['ChangeToOperator']           || 'x == "b"'
        'given:\ndef x = "a"\nexpect:\n(x ? x : "b") == "a"'            | ['GroovyConditionalCanBeElvis'] || '(x ?: "b")'
    }
}
