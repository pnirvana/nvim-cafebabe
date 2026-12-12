package shop.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import shop.Item;
import shop.StandardPriceService;

class CheckoutTest {
    private final Checkout checkout = new Checkout(new StandardPriceService());

    @Test
    void totalsItems() {
        checkout.add(new Item("tea", 300));
        System.out.println("hello from JUnit");
        assertEquals(300, checkout.total());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void singleItem(int cents) {
        checkout.add(new Item("x", cents));
        assertEquals(cents, checkout.total());
    }

    @Nested
    class WhenEmpty {
        @Test
        void isZero() {
            assertEquals(0, checkout.total());
        }
    }
}
