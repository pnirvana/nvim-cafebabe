package cafebabe

import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class LibraryFileSpec extends Specification {
    @TempDir Path root
    @TempDir Path cache

    def "library files take part in searches only while open"() {
        given:
        def use = root.resolve('src/main/java/a/Use.java')
        Files.createDirectories(use.parent)
        Files.writeString(use, 'package a; class Use { java.util.BitSet x; }')
        def engine = new Engine(cache)
        engine.project(Project.plain(root), Path.of(System.getProperty('java.home')))
        def lib = cache.resolve('library/some-1/java/util/BitSet.java')
        def files = { -> engine.references(engine.sources.get(use), 36, true)*.source()*.path.toSet() }

        when:
        Files.createDirectories(lib.parent)
        Files.writeString(lib, 'package java.util; class BitSet { BitSet other; }')
        engine.open(lib, Files.readString(lib), 0)

        then:
        use in files()

        when: 'the project is imported again'
        engine.project(Project.plain(root), Path.of(System.getProperty('java.home')))

        then:
        engine.sources.get(lib).scope != null
        use in files()

        when:
        engine.sources.close(lib)

        then:
        engine.sources.get(lib) == null
        files() == [use] as Set
    }
}
