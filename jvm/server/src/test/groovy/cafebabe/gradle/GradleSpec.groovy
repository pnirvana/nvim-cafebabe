package cafebabe.gradle

import cafebabe.J
import cafebabe.Project
import com.google.gson.Gson
import com.google.gson.JsonParser
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class GradleSpec extends Specification {
    @TempDir Path dir

    private write(String file, Map m) { Files.writeString(dir.resolve(file), new Gson().toJson(m)) }

    private Map project(String path, String name, Map extra = [:]) {
        def d = '/w' + (path == ':' ? '' : path.replace(':', '/'))
        [path: path, name: name, group: 'g', version: '1', dir: d, buildFile: d + '/build.gradle', target: d + '/build', gradleVersion: '8.10'] + extra
    }

    def "projects become modules in build order, with Maven's scopes"() {
        write('root.json', project(':', 'all', [packaging: 'pom']))
        write('_app.json', project(':app', 'app', [packaging: 'jar', sources: ['/w/app/src/main/java'], classes: '/w/app/build/classes/java/main',
                dependencies: [[project: ':lib', file: '/w/lib/build/libs/lib.jar', in: ['cc', 'rc', 'tcc', 'trc']],
                               [groupId: 'x', artifactId: 'api', version: '1', file: '/m/api-1.jar', in: ['cc', 'tcc']],
                               [groupId: 'x', artifactId: 'impl', version: '1', file: '/m/impl-1.jar', in: ['rc', 'trc']],
                               [groupId: 'x', artifactId: 'both', version: '1', file: '/m/both-1.jar', in: ['cc', 'rc', 'tcc', 'trc']],
                               [groupId: 'x', artifactId: 'junit', version: '5', file: '/m/junit-5.jar', in: ['tcc', 'trc']]],
                tree: [[project: ':lib', artifactId: 'lib']],
                test: [jvmArgs: ['-Xss2m', '-Da=b c'], systemProperties: [k: 'v'], environment: [E: '1'], workingDirectory: '/w/app', includes: [], excludes: [], maxHeapSize: '1g']]))
        write('_lib.json', project(':lib', 'lib', [packaging: 'jar']))

        when:
        def json = Gradle.combine(dir)
        def modules = J.objs(json, 'modules')
        def app = modules.find { J.str(it, 'path') == ':app' }

        then:
        J.str(json, 'tool') == 'gradle'
        modules.collect { J.str(it, 'path') } == [':', ':lib', ':app']
        J.objs(app, 'dependencies').collectEntries { [J.str(it, 'artifactId'), J.str(it, 'scope')] } == [lib: 'compile', api: 'provided', impl: 'runtime', both: 'compile', junit: 'test']
        J.bool(J.objs(app, 'dependencies')[0], 'reactor', false)
        J.str(J.objs(app, 'tree')[0], 'groupId') == 'g'
        J.str(J.sub(app, 'surefire'), 'argLine') == '-Xss2m "-Da=b c" -Xmx1g'
        J.strs(J.sub(app, 'surefire'), 'includes') == ['**/*']

        when: 'the model is used'
        def p = Project.of(Path.of('/w'), json)
        def m = p.modules.find { it.artifactId == 'app' }

        then:
        p.tool == 'gradle'
        m.main.visible()*.module*.artifactId == ['app', 'lib']
        m.main.jars() == [Path.of('/m/api-1.jar'), Path.of('/m/both-1.jar')]
        m.test.runtime().contains(Path.of('/m/junit-5.jar'))
        !m.main.runtime().contains(Path.of('/m/api-1.jar'))
    }

    def "projects of the same name in different places get different ids"() {
        write('root.json', project(':', 'all', [packaging: 'pom']))
        write('_a_core.json', project(':a:core', 'core', [packaging: 'jar']))
        write('_b_core.json', project(':b:core', 'core', [packaging: 'jar']))

        expect:
        J.objs(Gradle.combine(dir), 'modules').collect { J.str(it, 'artifactId') }.toSet() == ['all', 'core', 'b-core'] as Set
    }

    def "generated folders count as missing until the generators have run"() {
        def gen = dir.resolve('build/generated/api')
        def m = [path: ':', target: dir.resolve('build').toString(), sources: [dir.resolve('src/main/java').toString(), gen.toString()], generators: [':openApiGenerate']]
        def json = J.obj('modules', J.arr([com.google.gson.JsonParser.parseString(new Gson().toJson(m))], { it }))

        expect:
        Gradle.generators(json) == [':openApiGenerate']
        Gradle.missing(json)

        when:
        Files.createDirectories(gen)

        then:
        !Gradle.missing(json)
    }

    def "the JDK fits the Gradle version"() {
        expect:
        Gradle.javaRange([major, minor] as int[]) == range as int[]

        where:
        major | minor || range
        6     | 9     || [8, 15]
        7     | 6     || [8, 19]
        8     | 10    || [8, 23]
        9     | 1     || [17, 25]
    }
}
