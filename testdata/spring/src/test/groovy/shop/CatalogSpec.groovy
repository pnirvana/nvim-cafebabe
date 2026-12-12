package shop

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.test.context.ActiveProfiles
import org.spockframework.spring.SpringBean
import spock.lang.Specification

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CatalogSpec extends Specification {
    @Autowired Catalog catalog
    @Autowired ShopProperties properties
    @Autowired Limits limits
    @Autowired TestRestTemplate rest
    @SpringBean PriceService prices = Stub() {
        price(_) >> { Product p -> new Price(p.cents + 1, 'CHF') }
    }

    def "prices come from the replaced bean"() {
        given:
        def product = Product.builder().id(7).title('Tea').tag('hot').build()

        when:
        catalog.add(product)

        then:
        catalog.price(product).amount() == 101
        product.tags == ['hot']
        product.withTitle('Coffee').title == 'Coffee'
    }

    def "properties are bound"() {
        expect:
        properties.displayName == 'Corner Shop'
        properties.mail.host == 'mail.example.org'
        properties.mail.port == 2525
        limits.maxItems() == 10
    }

    def "products are served"() {
        when:
        def made = rest.postForObject('/api/products', [title: ' Milk '], Map)

        then:
        made.title == 'Milk'
        rest.getForObject("/api/products/$made.id/price", String) == '101 CHF'
    }
}
