package cafebabe.maven

import spock.lang.Requires
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

@Requires({ !os.windows })
class MavenSpec extends Specification {
    @TempDir Path repo

    private void wrapper(Path dir, boolean executable = true, boolean properties = true) {
        Files.createDirectories(dir.resolve('.mvn/wrapper'))
        Files.writeString(dir.resolve('mvnw'), '#!/bin/sh\n').toFile().setExecutable(executable)
        if (properties) Files.writeString(dir.resolve('.mvn/wrapper/maven-wrapper.properties'), 'distributionUrl=x\n')
    }

    private List<String> command(Path root, String configured = null) {
        def m = new Maven(repo, repo)
        m.command = configured
        m.base(root)
    }

    def "uses the wrapper of the project or of a directory above it in the repository"() {
        given:
        def module = Files.createDirectories(repo.resolve('a/b'))
        wrapper(repo)

        expect: "no repository, no looking around"
        command(repo) == [repo.resolve('mvnw').toString()]
        command(module) == ['mvn']

        when:
        Files.createDirectory(repo.resolve('.git'))

        then:
        command(module) == [repo.resolve('mvnw').toString()]

        when: "the nearest one wins"
        wrapper(module)

        then:
        command(module) == [module.resolve('mvnw').toString()]
    }

    def "copes with wrappers that are not executable or incomplete"() {
        when:
        wrapper(repo, executable, properties)

        then:
        command(repo) == expected.collect { it == 'mvnw' ? repo.resolve('mvnw').toString() : it }
        command(repo, 'mvnd') == ['mvnd']

        where:
        executable | properties || expected
        true       | true       || ['mvnw']
        false      | true       || ['sh', 'mvnw']
        true       | false      || ['mvn']
    }
}
