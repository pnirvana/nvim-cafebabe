package shop.app

import shop.Item
import shop.PriceService
import spock.lang.Specification
import spock.lang.Unroll

class CheckoutSpec extends Specification {
    PriceService prices = Mock()
    def checkout = new Checkout(prices)

    def "asks the price service for a total"() {
        given: "an item in the basket"
        def item = new Item('tea', 300)
        checkout.add(item)

        when:
        def total = checkout.total()

        then:
        1 * prices.total([item]) >> 250
        total == 250
        checkout.items.size() == 1
    }

    def "this one fails on purpose"() {
        expect:
        checkout.items.collect { it.name } == ['nope']
    }

    @Unroll
    def "adds #count items"() {
        when:
        count.times { checkout.add(new Item("i$it", it)) }

        then:
        checkout.items.size() == count
        checkout.items.every { it.cents < count }

        where:
        count << [1, 2]
    }
}
