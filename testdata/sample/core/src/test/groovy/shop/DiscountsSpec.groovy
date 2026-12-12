package shop

import spock.lang.Specification

class DiscountsSpec extends Specification {
    def discounts = new Discounts()

    def "applies a percentage"() {
        given:
        discounts.percent = percent

        when:
        def result = discounts.apply(cents)

        then:
        result == expected

        where:
        percent | cents || expected
        10      | 1000  || 900
        50      | 10    || 5
    }

    def "describes #item.name"() {
        expect:
        discounts.describe(item) == text

        where:
        item                                          | text
        Item.builder().name('tea').cents(100).build() | 'TEA: 90'
    }
}
