package cafebabe

import cafebabe.maven.Pom
import cafebabe.run.Runs
import com.google.gson.JsonObject
import spock.lang.Specification

class TextSpec extends Specification {
    private static String apply(String s, edits) {
        def t = new Text(s)
        edits.collect { it.asJsonObject }.collect { [t.offset(J.sub(J.sub(it, 'range'), 'start')), t.offset(J.sub(J.sub(it, 'range'), 'end')), it.get('newText').asString] }
                .sort { -it[0] }.inject(s) { r, e -> r.substring(0, e[0]) + e[2] + r.substring(e[1]) }
    }

    def "Groovy formatter indents and aligns data tables"() {
        given:
        def s = '''\
            class A extends Specification {
            def "max"() {
            expect:
            Math.max(a,b)==c
            where:
            a|b||c
            1 | 200 || 200
            }
            }
            '''.stripIndent()

        expect:
        apply(s, Format.groovy(new Text(s), 0, -1, 4, true, new JsonObject())) == '''\
            class A extends Specification {
                def "max"() {
                    expect:
                    Math.max(a, b) == c
                    where:
                    a | b   || c
                    1 | 200 || 200
                }
            }
            '''.stripIndent()
    }

    def "Groovy formatter indents below labels when asked"() {
        given:
        def s = '''\
            class A extends Specification {
                def "max"() {
                    given: "numbers"
                    def l = [1, 2].collect {
                        it + 1
                    }

                    // the action
                    when:
                    def m = call(
                        and: 1,
                        when: 2
                    )
                    then:
                    with(m) {
                        size() == 2
                    }
                    where:
                    a | b
                    1 | 2
                }

                def helper() {
                    1
                }
            }
            '''.stripIndent()
        def expected = '''\
            class A extends Specification {
                def "max"() {
                    given: "numbers"
                        def l = [1, 2].collect {
                            it + 1
                        }

                    // the action
                    when:
                        def m = call(
                            and: 1,
                            when: 2
                        )
                    then:
                        with(m) {
                            size() == 2
                        }
                    where:
                        a | b
                        1 | 2
                }

                def helper() {
                    1
                }
            }
            '''.stripIndent()
        def on = J.obj('indentLabels', true)

        expect:
        apply(s, Format.groovy(new Text(s), 0, -1, 4, true, on)) == expected
        apply(expected, Format.groovy(new Text(expected), 0, -1, 4, true, on)) == expected

        and: "switching it off restores the flat layout"
        apply(expected, Format.groovy(new Text(expected), 0, -1, 4, true, new JsonObject())) == s
    }

    def "formatting is stable and keeps multi-line strings"() {
        given:
        def s = 'class A {\n    def s = """\n  as is\n"""\n}\n'

        expect:
        apply(s, Format.groovy(new Text(s), 0, -1, 4, true, new JsonObject())) == s
    }

    def "surefire pattern #pattern #verb #name"() {
        expect:
        (name ==~ Runs.pattern(pattern)) == matches

        where:
        pattern          | name            | matches
        '**/*Spec'       | 'a.b.FooSpec'   | true
        '**/*Spec.java'  | 'FooSpec'       | true
        '**/*Spec'       | 'a.FooTest'     | false
        '**/Test*'       | 'a.b.TestFoo'   | true
        'a/b/*Test.java' | 'a.b.FooTest'   | true
        'a/b/*Test.java' | 'a.c.FooTest'   | false
        '**/*Test'       | 'a.FooTest$Sub' | true

        verb = matches ? 'matches' : 'skips'
    }

    def "newest version first"() {
        expect:
        ['1.0', '1.0-rc1', '1.10', '1.2', '2.0.1', '2.0'].sort(false) { a, b -> Pom.compare(a, b) } == ['2.0.1', '2.0', '1.10', '1.2', '1.0', '1.0-rc1']
    }
}
