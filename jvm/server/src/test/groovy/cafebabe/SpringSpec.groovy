package cafebabe

import cafebabe.spring.Config
import cafebabe.spring.Settings
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class SpringSpec extends Specification {
    static final String RES = 'src/main/resources/application.yml'
    static final String IMPORTS = 'import org.springframework.stereotype.*;import org.springframework.beans.factory.annotation.*;import org.springframework.web.bind.annotation.*;import org.springframework.context.annotation.*;import org.springframework.boot.context.properties.*;'

    @TempDir Path root
    Engine engine

    private void project(Map<String, String> files) {
        files.each { name, text ->
            def f = root.resolve(name)
            Files.createDirectories(f.parent)
            Files.writeString(f, text)
        }
        engine = new Engine(root.resolve('cache'))
        engine.project(Project.plain(root), Path.of(System.getProperty('java.home')))
    }

    private source(String name) { engine.sources.get(root.resolve(name)) }

    private List<String> warnings(String name) { engine.spring.diagnostics(source(name)).collect { it.asJsonObject.get('message').asString } }

    private List<String> titles() { engine.spring.endpoints().collect { it.asJsonObject.get('method').asString + ' ' + it.asJsonObject.get('path').asString } }

    private static Map<String, String> keys(String name, String text) {
        new Config(Path.of(name), new Text(text)).entries.findAll { !it.group() }.collectEntries { [it.key(), it.value()] }
    }

    def "reads YAML keys"() {
        expect:
        keys('application.yml', text) == expected

        where:
        text                                                  || expected
        'a:\n  b: 1 # one\n  c.d: "x # y"\ne: 2'              || ['a.b': '1', 'a.c.d': 'x # y', 'e': '2']
        'a:\n- x\n- y\nb: 1'                                  || ['a[0]': 'x', 'a[1]': 'y', 'b': '1']
        'a:\n  - k: 1\n    l: 2\n  - k: 3'                    || ['a[0].k': '1', 'a[0].l': '2', 'a[1].k': '3']
        'a: |\n  not: a key\nb: http://x:80/y'                || ['a': '…', 'b': 'http://x:80/y']
        'a:\n  "[x.y]": 1\n  b:\n'                            || ['a[x.y]': '1', 'a.b': '']
    }

    def "reads properties"() {
        expect:
        keys('application-dev.properties', '# c\na.b = 1\nc:2\nd\\:e=x\\\n  y\n') == ['a.b': '1', 'c': '2', 'd:e': 'xy']
    }

    def "knows the profile of a key"() {
        given:
        def c = new Config(Path.of('application.yml'), new Text('a: 1\n---\nspring.config.activate.on-profile: dev\na: 2'))

        expect:
        c.entries.findAll { it.key() == 'a' }.collect { c.profile(it) } == [null, 'dev']
    }

    def "relaxed names coincide"() {
        expect:
        Config.canon(a) == Config.canon('my.display-name')

        where:
        a << ['my.displayName', 'MY.DISPLAY_NAME', 'my.display-name']
    }

    def "checks injection points: #problem"() {
        given:
        project('src/main/java/p/Api.java': 'package p; public interface Api { }',
                'src/main/java/p/Impls.java': "package p; $IMPORTS $impls",
                'src/main/java/p/User.java': "package p; $IMPORTS import lombok.*; @Service $user")

        expect:
        warnings('src/main/java/p/User.java') == expected

        where:
        problem                  | impls                                                                                  | user                                                                        || expected
        'one bean'               | 'class I { } @Service class A implements Api { }'                                      | 'class User { User(Api api) { } }'                                          || []
        'no bean'                | 'class I { }'                                                                          | 'class User { User(Api api) { } }'                                          || ['No bean of type Api found']
        'no bean, Lombok'        | 'class I { }'                                                                          | '@RequiredArgsConstructor class User { private final Api api; Api other; }' || ['No bean of type Api found']
        'optional'               | 'class I { }'                                                                          | 'class User { User(java.util.Optional<Api> api, java.util.List<Api> l) { } }' || []
        'ambiguous'              | '@Service class A implements Api { } @Service class B extends A { }'                   | 'class User { @Autowired Api api; }'                                        || ['More than one Api bean: a, b']
        'primary'                | '@Service class A implements Api { } @Primary @Service class B implements Api { }'     | 'class User { @Autowired Api api; }'                                        || []
        'by name'                | '@Service class A implements Api { } @Service class B implements Api { }'              | 'class User { User(Api b) { } }'                                            || []
        'qualifier'              | '@Service("x") class A implements Api { } @Service class B implements Api { }'         | 'class User { User(@Qualifier("x") Api api) { } }'                          || []
        'wrong qualifier'        | '@Service class A implements Api { }'                                                  | 'class User { User(@Qualifier("x") Api api) { } }'                          || ["No Api bean is named 'x'"]
        'factory method'         | '@Configuration class A { @Bean Api api() { return null; } }'                          | 'class User { User(Api api) { } }'                                          || []
        'own stereotype'         | '@Service @interface Mine { } @Mine class A implements Api { }'                        | 'class User { User(Api api) { } }'                                          || []
        'profiles'               | '@Profile("a") @Service class A implements Api { } @Service class B implements Api { }' | 'class User { User(Api api) { } }'                                         || []
    }

    def "finds endpoints and what calls them"() {
        given:
        project('src/main/java/p/C.java': "package p; $IMPORTS @RestController @RequestMapping(C.BASE + \"/items\") class C { static final String BASE = \"/api\"; " +
                '@GetMapping String all() { return ""; } @GetMapping("/{id}") String one(@PathVariable long id, @PathVariable("no") int x) { return ""; } ' +
                '@RequestMapping(path = {"/a", "/b"}, method = RequestMethod.POST) void ab() { } }',
                'src/test/groovy/p/T.groovy': 'package p\nclass T { def t(c, id) { c.get("/api/items/$id?x=1"); c.postFor("http://localhost:80/api/items/a") } }')

        expect:
        titles() == ['GET /api/items', 'POST /api/items/a', 'POST /api/items/b', 'GET /api/items/{id}']
        warnings('src/main/java/p/C.java') == ["'no' is not a variable of /api/items/{id}"]

        when:
        def t = source('src/test/groovy/p/T.groovy')
        def called = [t.text.s.indexOf('items/$id'), t.text.s.indexOf('items/a')].collect { engine.definition(t, it).collect { l -> l.text().sub(l.span()) } }

        then:
        called == [['one'], ['ab']]
    }

    def "links configuration to the class that reads it"() {
        given:
        project('src/main/java/p/Props.java': "package p; $IMPORTS @ConfigurationProperties(\"my.app\") class Props { private String displayName; private Mail mail; static class Mail { int port; } }",
                'src/main/java/p/V.java': "package p; $IMPORTS class V { @Value(\"\${my.app.display-name}\") String v; }",
                (RES): 'my:\n  app:\n    display-name: x\n    mail:\n      port: 1\n')
        def props = source('src/main/java/p/Props.java')
        def yml = root.resolve(RES)

        when:
        def file = engine.spring.file(yml, new Text(Files.readString(yml)))

        then:
        file.definition(Files.readString(yml).indexOf('port')).size() == 1
        file.references(Files.readString(yml).indexOf('display')).size() == 2

        when:
        def edits = engine.rename(props, props.text.s.indexOf('displayName'), 'shownAs').getAsJsonArray('documentChanges').collectEntries {
            [it.asJsonObject.getAsJsonObject('textDocument').get('uri').asString.split('/').last(), it.asJsonObject.getAsJsonArray('edits').collect { e -> e.asJsonObject.get('newText').asString }]
        }

        then:
        edits == ['Props.java': ['shownAs'], 'V.java': ['shown-as'], 'application.yml': ['shown-as']]
    }

    def "checks configuration values"() {
        given:
        project('src/main/java/p/Props.java': "package p; $IMPORTS import java.time.Duration; @ConfigurationProperties(\"my\") class Props { enum Mode { FAST, VERY_SLOW } Mode mode; int size; boolean on; Duration wait; java.util.Map<String, String> tags; }")

        expect:
        engine.spring.file(root.resolve(RES), new Text(text)).diagnostics().collect { it.asJsonObject.get('code').asString } == codes

        where:
        text                                                        || codes
        'my:\n  mode: very-slow\n  size: 1\n  on: yes\n  wait: 5s'  || []
        'my:\n  tags:\n    anything.goes: 1\nother: 1'              || []
        'my:\n  mode: quick'                                        || ['invalid.value']
        'my:\n  size: big\n  wait: long'                            || ['invalid.value', 'invalid.value']
        'my:\n  sise: 1'                                            || ['unknown.property']
        'my:\n  size: ${SIZE:1}'                                    || []
    }
}
