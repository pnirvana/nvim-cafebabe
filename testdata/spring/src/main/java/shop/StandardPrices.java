package shop;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

@Service
@Primary
public class StandardPrices implements PriceService {
    @Override public Price price(Product product) {
        return new Price(product.getCents(), "EUR");
    }
}
