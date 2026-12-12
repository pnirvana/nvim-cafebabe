package cafebabe

import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class SpringInspectionSpec extends Specification {
    static final String IMPORTS = 'import org.springframework.stereotype.*;import org.springframework.beans.factory.annotation.*;import org.springframework.web.bind.annotation.*;import org.springframework.context.annotation.*;import org.springframework.scheduling.annotation.*;import org.springframework.transaction.annotation.*;import org.springframework.cache.annotation.*;import org.aspectj.lang.annotation.*;import java.util.*;\n'
    static final String ENTITY = 'package a; import java.util.*; class Book { private long id; private String title; private int cents; private Address address; private boolean checkedIn; String getTitle() { return title; } }\nclass Address { String city; String zipCode; }'

    @TempDir Path root
    Engine engine

    private void project(Map<String, String> files) {
        files.each { name, text ->
            def f = path(name)
            Files.createDirectories(f.parent)
            Files.writeString(f, text)
        }
        engine = new Engine(root.resolve('cache'))
        engine.project(Project.plain(root), Path.of(System.getProperty('java.home')))
    }

    private Path path(String name) { root.resolve(name.startsWith('src/') ? name : 'src/main/java/' + name) }

    private source(String name) { engine.sources.get(path(name)) }

    private List<String> found(String name) { engine.spring.inspect(source(name)).findAll { it.severity() < 4 }.collect { it.id() + ': ' + source(name).text.s.substring(it.span().start(), it.span().end()) } }

    private String fixed(String name) {
        def s = source(name).text.s
        engine.spring.inspect(source(name)).find { it.fixes() }.fixes()[0].edits().toSorted { -it.start() }.each { s = s.substring(0, it.start()) + it.text() + s.substring(it.end()) }
        s
    }

    private List<String> definition(String name, String marker, int delta = 0) {
        def s = source(name)
        (engine.spring.definition(s, s.text.s.indexOf(marker) + delta) ?: []).collect { it.text().s.substring(it.span().start(), it.span().end()) }
    }

    private List<String> implementation(String name, String marker, int delta = 0) {
        def s = source(name)
        (engine.spring.implementation(s, s.text.s.indexOf(marker) + delta) ?: []).collect { it.text().s.substring(it.span().start(), it.span().end()) }
    }

    def "checks #method"() {
        given:
        project('a/Book.java': ENTITY, 'a/Books.java': "package a; import java.util.*; interface Books extends org.springframework.data.repository.CrudRepository<Book, Long> { $method; }")

        expect:
        found('a/Books.java').collect { it.split(': ')[1] } == expected

        where:
        method                                                                              || expected
        'List<Book> findByTitle(String t)'                                                  || []
        'List<Book> findByTitel(String t)'                                                  || ['Titel']
        'List<Book> findByTitleAndCentsBetween(String t, int a, int b)'                     || []
        'List<Book> findByTitleAndPriceLessThan(String t, int a)'                           || ['Price']
        'List<Book> findTop3ByTitleContainingIgnoreCaseOrderByCentsDescTitleAsc(String t)'  || []
        'List<Book> findByTitleOrderByPriceDesc(String t)'                                  || ['Price']
        'List<Book> findByAddressCity(String c)'                                            || []
        'List<Book> findByAddress_ZipCode(String c)'                                        || []
        'List<Book> findByAddressStreet(String c)'                                          || ['AddressStreet']
        'List<Book> findByCheckedInTrue()'                                                  || []
        'List<Book> findByCheckedIn(boolean b)'                                             || []
        'List<Book> findByTitleIsNull(org.springframework.data.domain.Pageable p)'          || []
        'List<Book> findByTitle()'                                                          || ['findByTitle']
        'long countByTitleNotIn(Collection<String> t)'                                      || []
        'List<Book> findAllBy()'                                                            || []
        '@Query("x") List<Book> findByNothing(String t)'                                    || []
        'default List<Book> findByMagic(String t) { return null; }'                         || []
    }

    def "corrects a property name, and goes to the property"() {
        given:
        project('a/Book.java': ENTITY, 'a/Books.java': 'package a; interface Books extends org.springframework.data.repository.CrudRepository<Book, Long> { Book findByTitel(String t); Book findByAddressCityAndCents(String c, int n); }')

        expect:
        fixed('a/Books.java').contains('Book findByTitle(String t)')
        definition('a/Books.java', 'AddressCity', 2) == ['city']
        definition('a/Books.java', 'Cents', 2) == ['cents']
    }

    def "completes query methods"() {
        given:
        def text = 'package a; interface Books extends org.springframework.data.repository.CrudRepository<Book, Long> {\n    findByTitleAndC\n}'
        project('a/Book.java': ENTITY, 'a/Books.java': text)

        when:
        def it = new Items(source('a/Books.java').text, text.indexOf('AndC') + 4)
        engine.spring.completeMembers(source('a/Books.java'), it)
        def m = it.list.find { i -> i.get('label').asString == 'findByTitleAndCents' }

        then:
        it.list*.get('label')*.asString.toSet() == ['findByTitleAndCents', 'findByTitleAndCheckedIn'] as Set
        m.getAsJsonObject('textEdit').get('newText').asString == 'List<Book> findByTitleAndCents(String title, int cents);$0'
    }

    def "renaming a property renames its query methods"() {
        given:
        project('a/Book.java': ENTITY, 'a/Books.java': 'package a; interface Books extends org.springframework.data.repository.CrudRepository<Book, Long> { Book findByTitleAndAddressCity(String t, String c); }')

        expect:
        engine.spring.queries(Sym.field('a.Book', 'title'), 'name').values().toList() == ['findByNameAndAddressCity']
        engine.spring.queries(Sym.field('a.Address', 'city'), 'town').values().toList() == ['findByTitleAndAddressTown']
    }

    def "reports #expected"() {
        given:
        project('a/App.java': 'package a;' + IMPORTS + '@org.springframework.boot.autoconfigure.SpringBootApplication @EnableScheduling @EnableCaching class App { }', 'a/C.java': 'package a;' + IMPORTS + code)

        expect:
        found('a/C.java') == expected

        where:
        code                                                                                                  || expected
        '@Service class C { @Transactional private void x() { } }'                                            || ['SpringProxiedMethod: x']
        '@Service class C { @Transactional public void x() { } }'                                             || []
        '@Service class C { @Async public void x() { } }'                                                     || ['SpringMissingEnable: x']
        '@Service class C { @Cacheable("a") public int x() { return 1; } int y() { return x() + this.x(); } }' || ['SpringTransactionalMethodCallsInspection: x'] * 2
        '@Service class C { @Cacheable("a") public int x() { return 1; } int y(C c) { return c.x(); } }'       || []
        '@Service class C { @Scheduled(fixedDelay = 1) void x(int i) { } }'                                   || ['SpringScheduledMethod: x']
        '@Service class C { @Scheduled(cron = "0 1 * * *") void x() { } }'                                    || ['SpringScheduledMethod: "0 1 * * *"']
        '@Service class C { @Scheduled(cron = "0 0 1 * * *") private void x() { } }'                          || []
        '@Service class C { @Scheduled(cron = "${a.b}") void x() { } }'                                       || []
        '@Configuration class C { @Bean private String x() { return ""; } }'                                  || ['SpringProxiedMethod: x']
        '@Configuration class C { @Bean String x() { final int i = 1; return ""; } }'                         || []
        '@Service class C { @Value("a.b") String x; }'                                                        || ['SpringValueWithoutPlaceholder: "a.b"']
        'class C { @Autowired App app; }'                                                                     || ['SpringJavaAutowiredMembersInspection: app']
        '@Service class C { C(D d) { } }\n@Service class D { D(C c) { } }'                                    || ['SpringCircularDependency: d', 'SpringCircularDependency: c']
        '@Service class C { C(@Lazy D d) { } }\n@Service class D { D(C c) { } }'                              || []
        '@RestController class C { @GetMapping("/a/{x}") void a() { } @GetMapping("/a/{y}") void b() { } }'    || ['SpringDuplicateMapping: a', 'SpringDuplicateMapping: b']
        '@RestController class C { @GetMapping("/a") void a() { } @PostMapping("/a") void b() { } }'          || []
        '@Service class C { @Cacheable(cacheNames = "a", key = "#id + #name") public int x(int id) { return 1; } }' || ['SpringElInspection: #name']
        '@Service("me") class C { @Value("#{@me.y()}") int a; @Value("#{@you.x}") int b; @Value("#{@me.z}") int c; public int y() { return 1; } }' || ['SpringElInspection: @you', 'SpringElInspection: z']
    }

    def "fixes #code"() {
        given:
        project('a/App.java': 'package a;' + IMPORTS + '@org.springframework.boot.autoconfigure.SpringBootApplication @EnableScheduling class App { }', 'a/C.java': 'package a;' + IMPORTS + '@Service class C { ' + code + ' }')

        expect:
        fixed('a/C.java').endsWith('@Service class C { ' + expected + ' }')

        where:
        code                                              || expected
        '@Transactional private void x() { }'             || '@Transactional void x() { }'
        '@Scheduled(cron = "0 1 * * *") void x() { }'     || '@Scheduled(cron = "0 0 1 * * *") void x() { }'
        '@Value("a.b") String x;'                         || '@Value("${a.b}") String x;'
    }

    def "notices beans outside the component scan"() {
        given:
        project('a/b/App.java': 'package a.b; @org.springframework.boot.autoconfigure.SpringBootApplication class App { }', 'a/C.java': 'package a;' + IMPORTS + '@Service class C { }', 'a/b/D.java': 'package a.b;' + IMPORTS + '@Service class D { }')

        expect:
        found('a/C.java') == ['SpringComponentScan: C']
        found('a/b/D.java') == []
    }

    def "follows the pointcut #pointcut"() {
        given:
        project('a/One.java': 'package a;' + IMPORTS + '@Service class One { public String get(int i) { return ""; } @Transactional public void set() { } }', 'a/b/Two.java': 'package a.b;' + IMPORTS + '@Component class Two { public void set(String s) { } }',
                'a/X.java': 'package a;' + IMPORTS + '@Aspect @Component class X { @Pointcut("within(a.b..*)") void inB() { } @Before("' + pointcut + '") void advice() { } }')

        expect:
        implementation('a/X.java', 'advice') == targets
        found('a/X.java').collect { it.split(': ')[0] } == problems

        where:
        pointcut                                      || targets             | problems
        'execution(* a.*.*(..))'                      || ['get', 'set']      | []
        'execution(* a..*.*(..))'                     || ['get', 'set', 'set'] | []
        'execution(public String a.One.get(int))'     || ['get']             | []
        'execution(* set())'                          || ['set']             | []
        'inB()'                                       || ['set']             | []
        'execution(* a..*(..)) && !inB()'             || ['get', 'set']      | []
        '@annotation(org.springframework.transaction.annotation.Transactional)' || ['set'] | []
        'within(@org.springframework.stereotype.Service *)' || ['get', 'set'] | []
        'execution(@org.springframework.transaction.annotation.Transactional * *(..))' || ['set'] | []
        'bean(two)'                                   || ['set']             | []
        'execution(* a.Three.*(..))'                  || []                  | ['SpringAopPointcutExpressionInspection']
        'execution(* a.*.*(..)'                       || ['get', 'set', 'set'] | ['SpringAopErrorsInspection']
        'nowhere()'                                   || ['get', 'set', 'set'] | ['SpringAopErrorsInspection']
    }

    def "completes and follows SpEL"() {
        given:
        def text = 'package a;' + IMPORTS + '@Service class C { @Cacheable(cacheNames = "x", key = "#book.title") public int one(Book book) { return 1; } @Value("#{@c.one}") int x; @Value("#{@c.}") int y; @Cacheable(cacheNames = "x", key = "#") public int two(Book b) { return 1; } }'
        project('a/Book.java': ENTITY, 'a/C.java': text)
        def labels = { String m -> engine.spring.complete(source('a/C.java'), text.indexOf(m) + m.length())?.getAsJsonArray('items')?.collect { it.asJsonObject.get('label').asString } }

        expect:
        definition('a/C.java', '#book', 2) == ['book']
        definition('a/C.java', '#book.title', 7) == ['title']
        definition('a/C.java', '@c.one', 4) == ['one']
        labels('#{@') == ['c']
        labels('#{@c.o') == ['one']
        labels('int x; @Value("#{@c.') == ['one', 'two']
        labels('key = "#book.ti') == ['title']
        'b' in labels('int y; @Cacheable(cacheNames = "x", key = "#')
    }

    def "lists functional routes"() {
        given:
        project('a/R.java': 'package a;' + IMPORTS + 'import org.springframework.web.reactive.function.server.*;\n@Configuration class R { @Bean RouterFunction<ServerResponse> r(H h) { return RouterFunctions.route().path("/books", b -> b.GET("/{id}", h::one).POST("", h::add)).GET("/ping", h::ping).build(); }\n@Bean RouterFunction<ServerResponse> n(H h) { return nest(path("/n"), route(GET("/x"), h::x)); } }')

        expect:
        engine.spring.endpoints().collect { it.asJsonObject.get('method').asString + ' ' + it.asJsonObject.get('path').asString } == ['POST /books', 'GET /books/{id}', 'GET /n/x', 'GET /ping']
    }

    def "reads beans from XML"() {
        given:
        project('src/main/resources/beans.xml': '<beans xmlns="http://www.springframework.org/schema/beans">\n<!-- <bean id="no" class="a.S"/> -->\n<bean id="yes" class="a.S"/></beans>',
                'a/S.java': 'package a; class S { }', 'a/C.java': 'package a;' + IMPORTS + '@Service class C { C(S s) { } }')

        expect:
        engine.spring.beans().collect { it.asJsonObject.get('name').asString } == ['c', 'yes']
        implementation('a/C.java', 'S s', 2) == ['<bean']
        engine.spring.diagnostics(source('a/C.java')).size() == 0
    }
}
