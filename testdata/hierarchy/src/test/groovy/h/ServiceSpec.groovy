package h
import spock.lang.Specification
class ServiceSpec extends Specification {
    def service = new Service(new DbRepo())
    def "stores things"() {
        when:
        service.store("a")
        helper()
        then:
        noExceptionThrown()
    }
    void helper() { service.store("b") }
}
