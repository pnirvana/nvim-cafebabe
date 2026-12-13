package cafebabe

import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class HierarchySpec extends Specification {
    static final FILES = [
            'src/main/java/h/Repo.java'          : 'package h;\npublic interface Repo { void save(String s); }\n',
            'src/main/java/h/DbRepo.java'        : 'package h;\npublic class DbRepo implements Repo {\n    private final String url = url();\n    public void save(String s) { log(s); }\n    void log(String s) { }\n    static String url() { return ""; }\n}\n',
            'src/main/java/h/Service.java'       : 'package h;\nimport java.util.List;\npublic class Service {\n    private final Repo repo = new DbRepo();\n    public void store(String s) { repo.save(s); repo.save(s.trim()); }\n    void all(List<String> l) { l.forEach(this::store); DbRepo unused = null; }\n}\n',
            'src/main/java/h/Special.java'       : 'package h;\npublic class Special extends DbRepo { }\n',
            'src/test/groovy/h/ServiceTest.groovy': 'package h\nclass ServiceTest {\n    def service = new Service()\n    void "stores it"() {\n        service.store("a")\n        "b".trim()\n    }\n}\n']

    @TempDir Path root
    Engine engine

    def setup() {
        FILES.each { name, text ->
            def f = root.resolve(name)
            Files.createDirectories(f.parent)
            Files.writeString(f, text)
        }
        engine = new Engine(root.resolve('cache'))
        engine.project(Project.plain(root), Path.of(System.getProperty('java.home')))
    }

    private at(String file, String text, boolean types = false) {
        def name = FILES.keySet().find { it.endsWith('/' + file) }
        engine.prepareHierarchy(engine.sources.get(root.resolve(name)), FILES[name].indexOf(text), types).get(0).asJsonObject
    }

    private static names(list, String key = null) {
        list.collect { def i = key ? it.asJsonObject.getAsJsonObject(key) : it.asJsonObject; i.get('name').asString }
    }

    def "callers of #text"() {
        expect:
        names(engine.incomingCalls(at(file, text)), 'from') as Set == callers as Set

        where:
        file           | text           || callers
        'Service.java' | 'store('       || ['all(List)', 'stores it()']
        'Repo.java'    | 'save('        || ['store(String)']
        'DbRepo.java'  | 'save('        || ['store(String)']
        'DbRepo.java'  | 'log(String'   || ['save(String)']
        'DbRepo.java'  | 'url() {'      || ['url']
        'DbRepo.java'  | 'DbRepo'       || ['repo']
        'Service.java' | 'trim()'       || ['store(String)', 'stores it()']
    }

    def "every call in a caller is listed once"() {
        expect:
        engine.incomingCalls(at('Repo.java', 'save(')).get(0).asJsonObject.getAsJsonArray('fromRanges').size() == 2
    }

    def "what a method calls"() {
        when:
        def save = at('Repo.java', 'save(')

        then:
        names(engine.outgoingCalls(at('Service.java', 'store('), false), 'to') == ['save(String)', 'trim()']
        names(engine.outgoingCalls(at('DbRepo.java', 'DbRepo'), false), 'to') == ['url()']

        and: "implementations only on request"
        engine.outgoingCalls(save, false).size() == 0
        engine.outgoingCalls(save, true).collect { it.asJsonObject.getAsJsonObject('to').get('detail').asString } == ['h.DbRepo']
    }

    def "a place without a symbol stands for what is around it"() {
        expect:
        at('Service.java', '{ repo.save').get('name').asString == 'store(String)'
        at('Service.java', '{ repo.save', true).get('name').asString == 'Service'
    }

    def "types"() {
        expect:
        names(engine.subtypes(at('Repo.java', 'Repo', true))) == ['DbRepo']
        names(engine.subtypes(at('DbRepo.java', 'DbRepo', true))) == ['Special']
        names(engine.supertypes(at('DbRepo.java', 'DbRepo', true))) == ['Repo']
        names(engine.supertypes(at('Service.java', 'repo =', true))) == []
    }

    def "library types have a hierarchy as well"() {
        given:
        def list = at('Service.java', 'List<', true)

        expect:
        list.get('name').asString == 'List'
        !names(engine.supertypes(list)).disjoint(['SequencedCollection', 'Collection'])
        list.getAsJsonObject('data').get('library').asBoolean
    }
}
