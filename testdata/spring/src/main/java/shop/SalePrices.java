package shop;

import org.springframework.stereotype.Service;

@Service("sale")
public class SalePrices implements PriceService {
    @Override public Price price(Product product) {
        return new Price(product.getCents() / 2, "EUR");
    }
}
