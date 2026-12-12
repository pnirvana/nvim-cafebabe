package shop;

import java.util.List;

/** Looks up prices. */
public interface PriceService {
    /**
     * Price of one item.
     *
     * @param item the item to price
     * @return the price in cents
     */
    int priceOf(Item item);

    default int total(List<Item> items) {
        return items.stream().mapToInt(this::priceOf).sum();
    }
}
