package shop

/** Percentage discounts, written in Groovy and used from Java. */
class Discounts {
    int percent = 10

    int apply(int cents) {
        cents - cents * percent / 100 as int
    }

    String describe(Item item) {
        def label = item.name.toUpperCase()
        "${label}: ${apply(item.cents)}"
    }
}
