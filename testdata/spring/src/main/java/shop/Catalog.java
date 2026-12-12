package shop;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class Catalog {
    private final PriceService prices;
    private final ShopProperties properties;
    private final Map<Long, Product> products = new ConcurrentHashMap<>();

    public Product add(@NonNull Product product) {
        log.info("{}: adding {}", properties.getDisplayName(), product.getTitle());
        products.put(product.getId(), product);
        return product;
    }

    public Optional<Product> find(long id) { return Optional.ofNullable(products.get(id)); }

    public Collection<Product> all() { return products.values(); }

    public Price price(Product product) { return prices.price(product); }

    @SneakyThrows
    void pause() { Thread.sleep(properties.getTimeout().toMillis()); }
}
