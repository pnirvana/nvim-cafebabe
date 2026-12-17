package g.core

import spock.lang.Specification

class GreeterSpec extends Specification {
    def "greets by name"() {
        expect:
        new Greeter().greet("ann") == "Hello, Ann (1.0)"
    }
}
