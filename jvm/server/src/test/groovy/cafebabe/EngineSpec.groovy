package cafebabe

import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class EngineSpec extends Specification {
    @TempDir Path root
    Engine engine

    /** Creates a project from path -> content; '|' in a file marks the cursor. */
    private Map<String, Integer> project(Map<String, String> files) {
        def cursors = [:]
        files.each { name, text ->
            def f = root.resolve(name)
            Files.createDirectories(f.parent)
            if (text.contains('¦')) cursors[name] = text.indexOf('¦')
            Files.writeString(f, text.replace('¦', ''))
        }
        engine = new Engine(root.resolve('cache'))
        engine.project(Project.plain(root), Path.of(System.getProperty('java.home')))
        cursors
    }

    private source(String name) { engine.sources.get(root.resolve(name)) }

    private List<String> messages(String name) { engine.diagnostics(source(name)).collect { it.asJsonObject.get('message').asString } }

    private List<String> complete(String name, int at) { engine.complete(source(name), at).getAsJsonArray('items').collect { it.asJsonObject.get('label').asString } }

    def "Java and Groovy see each other"() {
        given:
        def at = project(
                'src/main/java/a/Greeter.java': 'package a;\npublic class Greeter {\n    public String greet(Person p) { return p.getNa¦me(); }\n}\n',
                'src/main/groovy/a/Person.groovy': 'package a\nclass Person {\n    String name\n    String hi() { new Greeter().greet(this) }\n}\n')

        expect:
        messages('src/main/java/a/Greeter.java') == []
        messages('src/main/groovy/a/Person.groovy') == []

        when:
        def loc = engine.definition(source('src/main/java/a/Greeter.java'), at.values().first())

        then: "a generated getter leads to its property"
        loc*.path()*.fileName*.toString() == ['Person.groovy']
        loc[0].text().sub(loc[0].span()) == 'name'
    }

    def "renaming a Groovy property updates Java accessors"() {
        given:
        def at = project(
                'src/main/java/a/Greeter.java': 'package a;\nclass Greeter {\n    String greet(Person p) { p.setName("x"); return p.getName(); }\n}\n',
                'src/main/groovy/a/Person.groovy': 'package a\nclass Person {\n    String na¦me\n}\n')

        when:
        def edit = engine.rename(source('src/main/groovy/a/Person.groovy'), at.values().first(), 'title')
        def texts = edit.getAsJsonArray('documentChanges').collectMany { it.asJsonObject.getAsJsonArray('edits').collect { e -> e.asJsonObject.get('newText').asString } }

        then:
        texts.sort() == ['getTitle', 'setTitle', 'title']
    }

    def "moving a class fixes packages and imports on both sides"() {
        given:
        project(
                'src/main/java/a/Order.java': 'package a;\npublic class Order { Item item; }\n',
                'src/main/java/a/Item.java': 'package a;\npublic class Item { }\n',
                'src/main/groovy/a/Shop.groovy': 'package a\nclass Shop { Order order }\n')

        when:
        def edit = engine.willRename(root.resolve('src/main/java/a/Order.java'), root.resolve('src/main/java/b/Purchase.java'))
        def texts = edit.getAsJsonArray('documentChanges').collectEntries { c ->
            [c.asJsonObject.getAsJsonObject('textDocument').get('uri').asString.split('/').last(), c.asJsonObject.getAsJsonArray('edits').collect { it.asJsonObject.get('newText').asString.trim() } as Set]
        }

        then:
        texts == ['Order.java': ['b', 'Purchase', 'import a.Item;'] as Set, 'Shop.groovy': ['import b.Purchase', 'Purchase'] as Set]
    }

    def "Lombok members follow their field"() {
        given:
        def f = new Decl(Decl.Kind.FIELD, field, 'A', [], new Text.Span(0, 0), null)
        f.detail = type
        f.annotations = ['Singular'] as Set

        expect:
        Lombok.names(f).contains(member)
        Lombok.renamed(member, f, to) == result

        where:
        field    | type      | member       | to        || result
        'title'  | 'String'  | 'getTitle'   | 'name'    || 'getName'
        'title'  | 'String'  | 'withTitle'  | 'name'    || 'withName'
        'title'  | 'String'  | 'title'      | 'name'    || 'name'
        'isOpen' | 'boolean' | 'setOpen'    | 'isShut'  || 'setShut'
        'isOpen' | 'boolean' | 'isOpen'     | 'shut'    || 'shut'
        'tags'   | 'List'    | 'tag'        | 'entries' || 'entry'
        'tags'   | 'List'    | 'clearTags'  | 'labels'  || 'clearLabels'
    }

    def "reports #problem"() {
        given:
        project((file): text)

        expect:
        messages(file).any { it.contains(message) }

        where:
        problem           | file                       | text                                                                | message
        'unknown symbols' | 'src/main/java/A.java'     | 'class A { int x = y; }'                                            | 'cannot find symbol'
        'syntax errors'   | 'src/main/groovy/B.groovy' | 'class B { void f() { if ( } }'                                     | 'Unexpected input'
        'type mismatches' | 'src/main/java/C.java'     | 'class C { String s = 1; }'                                         | 'incompatible types'
        'unused imports'  | 'src/main/groovy/D.groovy' | 'import java.util.regex.Pattern\nclass D { }'                       | 'Unused import'
    }

    def "completes members in unfinished #lang code"() {
        given:
        def at = project((file): text)

        expect:
        complete(file, at[file]).containsAll(expected)

        where:
        lang     | file                       | text                                                                     || expected
        'Java'   | 'src/main/java/A.java'     | 'import java.util.*;\nclass A { void f(List<String> l) {\n l.get(0).sub¦\n } }' || ['substring', 'subSequence']
        'Java'   | 'src/main/java/D.java'     | 'import java.util.*;\nclass D { String f(List<String> l) {\n return l.get(0).sub¦\n } }' || ['substring']
        'Java'   | 'src/main/java/E.java'     | 'class E { void f(String l) {\n l.sub¦;\n } }' || ['substring']
        'Groovy' | 'src/main/groovy/B.groovy' | 'class B { void f() {\n def l = ["a"]\n l.first().toU¦\n } }'            || ['toUpperCase']
        'Groovy' | 'src/main/groovy/C.groovy' | 'class C { void f() {\n [1, 2].colle¦\n } }'                             || ['collect', 'collectEntries']
    }

    def "completes the expression #typed before a line of #file"() {
        given:
        def at = project((file): text)
        def s = source(file), before = s.text

        when:
        def items = engine.completeExpression(s, before.line(at[file]), typed, typed.length()).collect { it.asJsonObject.get('word').asString }

        then:
        items.containsAll(expected)
        !items.any { it in absent }
        s.text.is(before)

        where:
        typed           | file                       | text                                                                                              || expected        | absent
        'l.get(0).sub'  | 'src/main/java/A.java'     | 'import java.util.*;\nclass A { void f(List<String> l) {\n  int x = 1;\n  ¦x++;\n } }'                || ['substring(']  | ['var', 'sout']
        'l.isE'         | 'src/main/java/B.java'     | 'import java.util.*;\nclass B { int f(List<String> l) {\n  return Math.max(1,\n   ¦l.size());\n } }' || ['isEmpty()']   | []
        'na'            | 'src/main/java/C.java'     | 'class C { String name; int f(int nado) {\n  ¦return 1;\n } }'                                     || ['name', 'nado'] | []
        'l.first().toU' | 'src/main/groovy/D.groovy' | 'class D { def f() {\n  def l = ["a"]\n  ¦l.size()\n } }'                                          || ['toUpperCase()'] | ['assert']
        'l.si'          | 'src/main/groovy/E.groovy' | 'class E { def f() {\n  def l = ["a"]\n  l.collect { it }\n   ¦.size()\n } }'                      || ['size()']      | []
    }

    def "offers Spock snippets in a class body, labels indented: #indent"() {
        given:
        def file = 'src/test/groovy/ASpec.groovy'
        def at = project('src/main/groovy/spock/lang/Specification.groovy': 'package spock.lang\nclass Specification { }',
                (file): "import spock.lang.Specification\nclass ASpec extends Specification {\n    def 'a'() { expect: true }\n\n    $typed\n}\n".toString())
        engine.settings = J.obj('format', J.obj('groovy', J.obj('indentLabels', indent)))

        when:
        def items = engine.complete(source(file), at[file]).getAsJsonArray('items').collect { it.asJsonObject }
        def item = items.find { it.get('label').asString == 'feature' }

        then:
        item.getAsJsonObject('textEdit').get('newText').asString.contains(text)

        where:
        typed   | indent || text
        'fea¦'  | false  || '\n\tgiven:\n\t$0'
        'fea¦'  | true   || '\n\tgiven:\n\t\t$0'
        '¦'     | true   || '\n\tgiven:\n\t\t$0'
    }
}
