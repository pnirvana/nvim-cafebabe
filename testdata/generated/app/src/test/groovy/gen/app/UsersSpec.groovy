package gen.app

import gen.api.User

import spock.lang.Specification

class UsersSpec extends Specification {
    def "maps generated classes"() {
        given:
        def user = new User(Names.FIRST, 36)

        expect:
        Users.MAPPER.person(user).age == 36
        Users.direct().person(user).name == "Ada"
        Users.greet(user) == "hello Ada"
    }
}
