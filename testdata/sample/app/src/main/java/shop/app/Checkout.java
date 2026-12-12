package shop.app;

import java.util.ArrayList;
import java.util.List;

import shop.Item;
import shop.PriceService;

public class Checkout {
    private final PriceService prices;
    private final List<Item> items = new ArrayList<>();

    public Checkout(PriceService prices) {
        this.prices = prices;
    }

    public void add(Item item) {
        items.add(item);
    }

    public int total() {
        return prices.total(items);
    }

    public List<Item> getItems() {
        return items;
    }
}
