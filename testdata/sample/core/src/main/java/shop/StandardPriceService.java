package shop;

public class StandardPriceService implements PriceService {
    private final Discounts discounts = new Discounts();

    @Override
    public int priceOf(Item item) {
        int base = item.getCents();
        return item.isDiscounted() ? discounts.apply(base) : base;
    }
}
